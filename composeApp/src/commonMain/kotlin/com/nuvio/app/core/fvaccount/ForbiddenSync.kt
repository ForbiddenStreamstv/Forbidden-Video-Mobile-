package com.nuvio.app.core.fvaccount

import co.touchlab.kermit.Logger
import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.home.PosterShape
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.profiles.ProfilePushPayload
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.watchprogress.WatchProgressCodec
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.WatchProgressStorage
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Forbidden Video: keeps this phone in step with the forbiddentv.com account, which the TV app
 * uses too: the addon list, the profiles and each profile's watch progress.
 *
 * Profiles and progress are stored on the website in the TV app's own format (see the TV app's
 * ProfileBackup.kt and site/src/backup.js), so a TV and a phone share them:
 *  - "profiles"                                  {profiles_json: "[...]"}
 *  - "watch_progress_recent_preferences[_pN]"    {watch_progress_map: {t:"s", v:"{key: progress}"}}
 *  - "watch_progress_archive_preferences[_pN]"   same, older entries
 *  - "library_preferences[_pN]"                  {library_items: {t:"ss", v:["<SavedLibraryItem json>", ...]}, ...}
 */
object ForbiddenSync {
    private val log = Logger.withTag("ForbiddenSync")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var loop: Job? = null

    private const val PROFILES = "profiles"
    private const val RECENT = "watch_progress_recent_preferences"
    private const val ARCHIVE = "watch_progress_archive_preferences"
    private const val LIBRARY = "library_preferences"
    private const val RECENT_LIMIT = 200
    private const val INTERVAL_MS = 5 * 60 * 1000L

    /** True right after signing in, until the account's profiles have been loaded. */
    val restoring = kotlinx.coroutines.flow.MutableStateFlow(false)

    /** The TV's profile list as last seen, to keep fields this app doesn't use (kids ages). */
    private var lastRemoteProfiles: Map<Int, JsonObject> = emptyMap()

    fun start() {
        if (loop?.isActive == true) {
            requestSync()
            return
        }
        scope.launch { ForbiddenRowLayout.refresh() }
        loop = scope.launch {
            while (isActive) {
                runCatching { syncNow() }.onFailure { log.w(it) { "Sync failed" } }
                delay(INTERVAL_MS)
            }
        }
    }

    fun requestSync() {
        scope.launch { runCatching { syncNow() }.onFailure { log.w(it) { "Sync failed" } } }
    }

    /** Right after signing in: pull the account's profiles etc., then keep syncing. */
    fun restoreAfterSignIn() {
        restoring.value = true
        scope.launch {
            try {
                runCatching { syncNow() }.onFailure { log.w(it) { "Sync after sign-in failed" } }
            } finally {
                restoring.value = false
            }
            start()
        }
    }

    suspend fun afterSignIn() {
        runCatching { syncNow() }.onFailure { log.w(it) { "Sync after sign-in failed" } }
        start()
    }

    /** After signing out: the next account signed in takes its own copy of everything. */
    fun forgetSyncState() {
        loop?.cancel()
        loop = null
        FvStorage.putString(KEY_STATE, null)
        lastRemoteProfiles = emptyMap()
    }

    suspend fun syncNow() = mutex.withLock {
        if (!ForbiddenAccount.isSignedIn) return@withLock
        val user = ForbiddenAccount.username ?: return@withLock
        val state = loadState()
        if (state["account"] != user) {
            state.clear()
            state["account"] = user
        }

        // 1) Addons from the website, plus the website's "Streaming Services" catalogs first. Those
        //    only feed the previews at the top of Home: they aren't shown as Home rows or in the
        //    Movies / TV Shows browse lists (HomeRepository, SearchRepository).
        ForbiddenAccount.addonUrls()?.let { urls ->
            fun norm(u: String) = u.trim().lowercase().substringBefore('?').removeSuffix("/manifest.json").trimEnd('/')
            val builtIns = (listOf(ForbiddenAccount.builtInCatalogsUrl) + ForbiddenAccount.extraBuiltInAddons).map(::norm).toSet()
            val all = listOf(ForbiddenAccount.builtInCatalogsUrl) +
                urls.filterNot { norm(it) in builtIns || ForbiddenAccount.isRetiredAddon(it) } +
                ForbiddenAccount.extraBuiltInAddons
            val ids = ProfileRepository.state.value.profiles.map { it.profileIndex }
            AddonRepository.applyAccountAddons(all, ids)
        }

        // 2) The backup index: name -> hash.
        val index = ForbiddenAccount.call(HttpMethod.Get, "/api/backup", null)
        if (index.status == 401) {
            AuthRepository.onAccountSignedOutRemotely()
            return@withLock
        }
        if (index.status !in 200..299) return@withLock
        val remote = HashMap<String, String>()
        (index.body["files"] as? JsonArray)?.forEach { f ->
            val o = f as? JsonObject ?: return@forEach
            val name = o["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            remote[name] = o["hash"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }

        syncProfiles(state, remote[PROFILES])
        syncProgress(state, remote, ProfileRepository.activeProfileId)
        runCatching { syncLibrary(state, remote, ProfileRepository.activeProfileId) }
            .onFailure { log.w(it) { "Library sync failed" } }
        saveState(state)
    }

    // ---- profiles ----

    private suspend fun syncProfiles(state: MutableMap<String, String>, remoteHash: String?) {
        val localSig = fnv(profilesSignature())
        val lastLocal = state["h:$PROFILES"]
        val lastRemote = state["r:$PROFILES"]
        val neverSynced = lastLocal == null && lastRemote == null
        val localChanged = lastLocal != localSig
        val remoteChanged = remoteHash != null && remoteHash != lastRemote

        if (remoteHash != null && (neverSynced || remoteChanged || lastRemoteProfiles.isEmpty())) {
            val file = getFile(PROFILES) ?: return
            val list = file["profiles_json"]?.jsonPrimitive?.contentOrNull
                ?.let { runCatching { ForbiddenAccount.json.parseToJsonElement(it).jsonArray }.getOrNull() }
                ?: return
            lastRemoteProfiles = list.mapNotNull { it as? JsonObject }
                .mapNotNull { o -> o["id"]?.jsonPrimitive?.intOrNull?.let { it to o } }.toMap()
            val remoteAges = lastRemoteProfiles.mapNotNull { (id, o) -> o.int("kidsAge")?.let { id to it } }.toMap()
            if (neverSynced || (remoteChanged && !localChanged)) {
                val payloads = lastRemoteProfiles.values.sortedBy { it["id"]!!.jsonPrimitive.intOrNull ?: 0 }.map { o ->
                    ProfilePushPayload(
                        profileIndex = o.int("id") ?: 1,
                        name = o.str("name") ?: "Profile",
                        avatarColorHex = o.str("avatarColorHex") ?: "#1E88E5",
                        usesPrimaryAddons = o.bool("usesPrimaryAddons") ?: false,
                        usesPrimaryPlugins = o.bool("usesPrimaryPlugins") ?: false,
                        avatarId = o.str("avatarId"),
                        avatarUrl = o.str("avatarUrl"),
                        profileBackgroundId = o.str("profileBackgroundId"),
                        profileBackgroundUrl = o.str("profileBackgroundUrl"),
                    )
                }
                if (payloads.isNotEmpty()) ProfileRepository.pushProfiles(payloads)
                ForbiddenKids.saveAges(remoteAges)
                state["h:$PROFILES"] = fnv(profilesSignature())
                state["r:$PROFILES"] = remoteHash
                return
            }
        }
        if (localChanged || remoteHash == null) {
            val profiles = ProfileRepository.state.value.profiles
            if (profiles.isEmpty()) return
            val array = buildJsonArray {
                profiles.sortedBy { it.profileIndex }.forEach { p ->
                    val old = lastRemoteProfiles[p.profileIndex]
                    add(buildJsonObject {
                        put("id", p.profileIndex)
                        put("name", p.name)
                        put("avatarColorHex", p.avatarColorHex)
                        put("usesPrimaryAddons", p.usesPrimaryAddons)
                        put("usesPrimaryPlugins", p.usesPrimaryPlugins)
                        p.avatarId?.let { put("avatarId", it) }
                        p.avatarUrl?.let { put("avatarUrl", it) }
                        p.profileBackgroundId?.let { put("profileBackgroundId", it) }
                        p.profileBackgroundUrl?.let { put("profileBackgroundUrl", it) }
                        // Kids age group (set on the TV or this phone).
                        val age = ForbiddenKids.loadAges()[p.profileIndex]
                        if (age != null) put("kidsAge", age)
                    })
                }
            }
            val data = buildJsonObject { put("profiles_json", array.toString()) }
            val hash = fnv(data.toString())
            if (putFile(PROFILES, hash, data)) {
                state["h:$PROFILES"] = localSig
                state["r:$PROFILES"] = hash
            }
        }
    }

    private fun profilesSignature(): String =
        ProfileRepository.state.value.profiles.sortedBy { it.profileIndex }.joinToString("|") { p ->
            listOf(p.profileIndex, p.name, p.avatarColorHex, p.avatarId, p.avatarUrl, p.usesPrimaryAddons,
                p.profileBackgroundId, p.profileBackgroundUrl, ForbiddenKids.loadAges()[p.profileIndex]).joinToString(",")
        }

    // ---- watch progress (active profile) ----

    private suspend fun syncProgress(state: MutableMap<String, String>, remote: Map<String, String>, profileId: Int) {
        val recentName = fileName(RECENT, profileId)
        val archiveName = fileName(ARCHIVE, profileId)
        val remoteSig = (remote[recentName] ?: "") + "/" + (remote[archiveName] ?: "")
        val remoteMap = LinkedHashMap<String, JsonObject>()
        if (remoteSig != "/" && remoteSig != state["r:$recentName"]) {
            for (name in listOf(archiveName, recentName)) {
                val file = getFile(name) ?: continue
                val mapJson = (file["watch_progress_map"] as? JsonObject)?.get("v")?.jsonPrimitive?.contentOrNull ?: continue
                val map = runCatching { ForbiddenAccount.json.parseToJsonElement(mapJson).jsonObject }.getOrNull() ?: continue
                map.forEach { (k, v) -> (v as? JsonObject)?.let { remoteMap[k] = it } }
            }
            val entries = remoteMap.values.mapNotNull { it.toEntry() }
            if (entries.isNotEmpty()) WatchProgressRepository.applyExternalProgress(entries)
        }

        // Everything this phone has for the profile, in the TV's format (newest wins per title).
        val local = WatchProgressStorage.loadPayload(profileId)
            ?.let { runCatching { WatchProgressCodec.decodeEntries(it) }.getOrNull() }
            .orEmpty()
        val merged = LinkedHashMap<String, JsonObject>(remoteMap)
        local.forEach { e ->
            val o = e.toTvJson() ?: return@forEach
            val key = tvKey(e)
            val existing = merged[key]
            val existingTime = existing?.get("lastWatched")?.jsonPrimitive?.longOrNull ?: -1L
            if (e.lastUpdatedEpochMs >= existingTime) merged[key] = o
        }
        val localSig = fnv(merged.entries.sortedBy { it.key }.joinToString("|") { "${it.key}:${it.value["position"]}:${it.value["lastWatched"]}" })
        if (localSig == state["h:$recentName"] && remoteSig == state["r:$recentName"]) return
        if (merged.isEmpty()) {
            state["r:$recentName"] = remoteSig
            return
        }
        val sorted = merged.entries.sortedByDescending { it.value["lastWatched"]?.jsonPrimitive?.longOrNull ?: 0L }
        val recent = sorted.take(RECENT_LIMIT)
        val archive = sorted.drop(RECENT_LIMIT)
        val okRecent = putProgressFile(recentName, recent)
        val okArchive = if (archive.isNotEmpty() || remote[archiveName] != null) putProgressFile(archiveName, archive) else true
        if (okRecent && okArchive) {
            // Read the new hashes back so the next sync knows nothing changed.
            val index = ForbiddenAccount.call(HttpMethod.Get, "/api/backup", null)
            val hashes = HashMap<String, String>()
            (index.body["files"] as? JsonArray)?.forEach { f ->
                val o = f as? JsonObject ?: return@forEach
                hashes[o.str("name") ?: return@forEach] = o.str("hash").orEmpty()
            }
            state["h:$recentName"] = localSig
            state["r:$recentName"] = (hashes[recentName] ?: "") + "/" + (hashes[archiveName] ?: "")
        }
    }

    private suspend fun putProgressFile(name: String, entries: List<Map.Entry<String, JsonObject>>): Boolean {
        val map = buildJsonObject { entries.forEach { put(it.key, it.value) } }
        val data = buildJsonObject {
            put("watch_progress_map", buildJsonObject {
                put("t", "s")
                put("v", map.toString())
            })
        }
        return putFile(name, fnv(data.toString()), data)
    }

    private fun tvKey(e: WatchProgressEntry): String =
        if (e.seasonNumber != null && e.episodeNumber != null) "${e.parentMetaId}_s${e.seasonNumber}e${e.episodeNumber}"
        else e.parentMetaId

    private fun WatchProgressEntry.toTvJson(): JsonObject? {
        if (parentMetaId.isBlank()) return null
        val type = if (parentMetaType.equals("series", true) || parentMetaType.equals("tv", true) || seasonNumber != null) "series" else "movie"
        return buildJsonObject {
            put("contentId", parentMetaId)
            put("contentType", type)
            put("name", title)
            poster?.let { put("poster", it) }
            background?.let { put("backdrop", it) }
            logo?.let { put("logo", it) }
            put("videoId", videoId)
            seasonNumber?.let { put("season", it) }
            episodeNumber?.let { put("episode", it) }
            episodeTitle?.let { put("episodeTitle", it) }
            put("position", lastPositionMs)
            put("duration", durationMs)
            put("lastWatched", lastUpdatedEpochMs)
            progressPercent?.let { put("progressPercent", it) }
            put("source", "local")
            put("excludedNextUpSeasons", JsonArray(emptyList()))
            put("isProviderPlaybackPosition", false)
        }
    }

    private fun JsonObject.toEntry(): WatchProgressEntry? {
        val contentId = str("contentId") ?: return null
        val type = str("contentType") ?: "movie"
        val season = int("season")
        val episode = int("episode")
        return WatchProgressEntry(
            contentType = type,
            parentMetaId = contentId,
            parentMetaType = type,
            videoId = str("videoId") ?: contentId,
            title = str("name") ?: "",
            logo = str("logo"),
            poster = str("poster"),
            background = str("backdrop"),
            seasonNumber = season,
            episodeNumber = episode,
            episodeTitle = str("episodeTitle"),
            lastPositionMs = long("position") ?: 0L,
            durationMs = long("duration") ?: 0L,
            lastUpdatedEpochMs = long("lastWatched") ?: 0L,
            progressPercent = (this["progressPercent"] as? JsonPrimitive)?.floatOrNull,
        )
    }

    // ---- website ----

    // ---- library (saved movies and shows) ----

    /**
     * Three-way merge against the set of titles both sides had at the last sync, so a title
     * added on either device is kept and a title removed on either device stays removed.
     */
    private suspend fun syncLibrary(state: MutableMap<String, String>, remote: Map<String, String>, profileId: Int) {
        val name = fileName(LIBRARY, profileId)
        val remoteHash = remote[name]
        val local = LibraryRepository.localItemsFor(profileId).associateBy { libKey(it.type, it.id) }
        val localSig = fnv(local.keys.sorted().joinToString("|"))
        val base: Set<String>? = state["lib:$name"]?.let { if (it.isEmpty()) emptySet() else it.split("\n").toSet() }
        val remoteChanged = remoteHash != null && remoteHash != state["r:$name"]
        val localChanged = localSig != state["h:$name"]
        if (!remoteChanged && !localChanged && base != null) return

        var remoteFile: JsonObject? = null
        if (remoteHash != null && (remoteChanged || base == null)) {
            remoteFile = getFile(name) ?: return
        }
        val remoteItems: Map<String, JsonObject>? = remoteFile?.let(::parseTvLibrary)

        val mergedKeys: Set<String> = when {
            remoteItems == null -> local.keys
            base == null -> local.keys + remoteItems.keys
            else -> (local.keys + remoteItems.keys) - (base - local.keys) - (base - remoteItems.keys)
        }
        val merged = mergedKeys.mapNotNull { key ->
            local[key] ?: remoteItems?.get(key)?.toLibraryItem()
        }

        if (mergedKeys != local.keys) LibraryRepository.applyAccountLibrary(profileId, merged)

        val remoteKeys = remoteItems?.keys ?: base ?: emptySet()
        var newRemoteHash = remoteHash
        val needsUpload = (remoteHash == null && merged.isNotEmpty()) ||
            (remoteHash != null && mergedKeys != remoteKeys)
        if (needsUpload) {
            if (remoteFile == null && remoteHash != null) remoteFile = getFile(name) ?: return
            val keep = remoteFile
            val itemsJson = merged.sortedBy { libKey(it.type, it.id) }.map { it.toTvLibraryJson().toString() }
            val data = buildJsonObject {
                keep?.forEach { (k, v) -> if (k != "library_items") put(k, v) }
                put("library_items", buildJsonObject {
                    put("t", "ss")
                    put("v", buildJsonArray { itemsJson.forEach { add(JsonPrimitive(it)) } })
                })
            }
            if (!putFile(name, fnv(data.toString()), data)) return
            val index = ForbiddenAccount.call(HttpMethod.Get, "/api/backup", null)
            (index.body["files"] as? JsonArray)?.forEach { f ->
                val o = f as? JsonObject ?: return@forEach
                if (o.str("name") == name) newRemoteHash = o.str("hash")
            }
        }
        state["lib:$name"] = mergedKeys.sorted().joinToString("\n")
        state["h:$name"] = fnv(mergedKeys.sorted().joinToString("|"))
        newRemoteHash?.let { state["r:$name"] = it }
    }

    private fun libKey(type: String, id: String) = type.lowercase() + "|" + id

    private fun parseTvLibrary(file: JsonObject): Map<String, JsonObject> {
        val arr = (file["library_items"] as? JsonObject)?.get("v") as? JsonArray ?: return emptyMap()
        val out = LinkedHashMap<String, JsonObject>()
        arr.forEach { el ->
            val text = (el as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val o = runCatching { ForbiddenAccount.json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return@forEach
            val id = o.str("id") ?: return@forEach
            val type = o.str("type") ?: return@forEach
            out[libKey(type, id)] = o
        }
        return out
    }

    /** The TV app's SavedLibraryItem, as Gson writes it. */
    private fun LibraryItem.toTvLibraryJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("type", type)
        put("name", name)
        poster?.let { put("poster", it) }
        put("posterShape", when (posterShape) {
            PosterShape.Landscape -> "LANDSCAPE"
            PosterShape.Square -> "SQUARE"
            else -> "POSTER"
        })
        banner?.let { put("background", it) }
        description?.let { put("description", it) }
        releaseInfo?.let { put("releaseInfo", it) }
        imdbRating?.toFloatOrNull()?.let { put("imdbRating", it) }
        put("genres", buildJsonArray { genres.forEach { add(JsonPrimitive(it)) } })
        addonBaseUrl?.let { put("addonBaseUrl", it) }
        logo?.let { put("logo", it) }
        put("addedAt", savedAtEpochMs)
    }

    private fun JsonObject.toLibraryItem(): LibraryItem? {
        val id = str("id") ?: return null
        val type = str("type") ?: return null
        return LibraryItem(
            id = id,
            type = type,
            name = str("name") ?: id,
            poster = str("poster"),
            banner = str("background"),
            logo = str("logo"),
            description = str("description"),
            releaseInfo = str("releaseInfo"),
            imdbRating = (this["imdbRating"] as? JsonPrimitive)?.floatOrNull?.let { r ->
                if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()
            },
            genres = (this["genres"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
            posterShape = when (str("posterShape")) {
                "LANDSCAPE" -> PosterShape.Landscape
                "SQUARE" -> PosterShape.Square
                else -> PosterShape.Poster
            },
            addonBaseUrl = str("addonBaseUrl"),
            savedAtEpochMs = long("addedAt") ?: 0L,
        )
    }

    private suspend fun getFile(name: String): JsonObject? {
        val res = ForbiddenAccount.call(HttpMethod.Get, "/api/backup/file?name=$name", null)
        if (res.status !in 200..299) return null
        return res.body["data"] as? JsonObject
    }

    private suspend fun putFile(name: String, hash: String, data: JsonObject): Boolean {
        val body = buildJsonObject {
            put("name", name)
            put("hash", hash)
            put("data", data)
        }
        val res = ForbiddenAccount.call(HttpMethod.Put, "/api/backup/file", body.toString())
        return res.status in 200..299
    }

    // ---- helpers ----

    private fun fileName(feature: String, profileId: Int) = if (profileId == 1) feature else "${feature}_p$profileId"

    private const val KEY_STATE = "sync_state"

    private fun loadState(): MutableMap<String, String> {
        val raw = FvStorage.getString(KEY_STATE) ?: return mutableMapOf()
        return runCatching {
            ForbiddenAccount.json.parseToJsonElement(raw).jsonObject
                .mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }.toMutableMap()
        }.getOrElse { mutableMapOf() }
    }

    private fun saveState(state: Map<String, String>) {
        FvStorage.putString(KEY_STATE, buildJsonObject { state.forEach { (k, v) -> put(k, v) } }.toString())
    }

    private fun fnv(text: String): String {
        var h = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
        for (ch in text) {
            h = h xor ch.code.toLong()
            h *= 0x100000001b3L
        }
        return "fv" + h.toULong().toString(16) + "-" + text.length
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull

    @Suppress("unused")
    private fun JsonElement?.isNullish() = this == null || this is JsonNull
}
