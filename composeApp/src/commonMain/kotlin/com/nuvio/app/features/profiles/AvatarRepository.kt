package com.nuvio.app.features.profiles

import co.touchlab.kermit.Logger
import com.nuvio.app.core.network.ServerConfigurationRepository
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.features.membership.CosmeticEntitlement
import com.nuvio.app.features.membership.MemberAccessRepository
import com.nuvio.app.features.membership.MemberAssetStorage
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import io.github.jan.supabase.storage.storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private const val MemberAvatarBucket = "membership-profile-avatars"
private val AvatarCatalogRefreshInterval = 15.minutes

@Serializable
private data class StoredAvatarCatalogPayload(
    val items: List<AvatarCatalogItem> = emptyList(),
    val memberItems: List<MemberAvatarCatalogItem> = emptyList(),
)

@Serializable
private data class MemberAvatarCatalogItem(
    val id: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("storage_path") val storagePath: String,
    val category: String,
    @SerialName("sort_order") val sortOrder: Int = 0,
    @SerialName("bg_color") val bgColor: String? = null,
    @SerialName("asset_version") val assetVersion: Int,
)

internal fun availableAvatarCatalog(
    standardCatalog: List<AvatarCatalogItem>,
    memberCatalog: List<AvatarCatalogItem>,
    hasMemberAccess: Boolean,
): List<AvatarCatalogItem> = standardCatalog + if (hasMemberAccess) memberCatalog else emptyList()

object AvatarRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("AvatarRepository")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _avatars = MutableStateFlow<List<AvatarCatalogItem>>(emptyList())
    val avatars: StateFlow<List<AvatarCatalogItem>> = _avatars.asStateFlow()

    private var standardCatalog = emptyList<AvatarCatalogItem>()
    private var memberCatalog = emptyList<AvatarCatalogItem>()
    private var memberCatalogMetadata = emptyList<MemberAvatarCatalogItem>()
    private var standardLoaded = false
    private var cacheHydrated = false
    private var accessObserverStarted = false
    private var standardFetchInFlight = false
    private var memberFetchInFlight = false
    private var hasMemberAccess = false
    private var lastStandardRefresh: TimeMark? = null
    private var lastMemberRefresh: TimeMark? = null

    suspend fun shareableImageUrl(profile: NuvioProfile): String? {
        val storage = "${ServerConfigurationRepository.active.value.backendUrl}/storage/v1/object/"
        normalizedAvatarUrl(profile.avatarUrl)?.let { url -> return url.takeIf { it.startsWith(storage) } }
        val avatar = profile.avatarId?.let { id -> avatars.value.firstOrNull { it.id == id } } ?: return null
        avatar.localImageUrl?.let { return it } // Forbidden Video: bundled avatar, same path on the TV
        if (!avatar.memberOnly) return avatar.storagePath.takeIf { it.isNotBlank() }?.let(::avatarStorageUrl)
        return try {
            SupabaseProvider.client.storage[MemberAvatarBucket].createSignedUrl(avatar.storagePath, 1.days)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Unable to share supporter avatar ${avatar.id}" }
            null
        }
    }

    suspend fun fetchAvatars() {
        hydrateFromCacheIfNeeded()
        ensureMemberAccessObserver()
        if (standardLoaded && standardCatalog.isNotEmpty()) {
            publishCatalog()
            return
        }
        fetchStandardCatalog()
    }

    suspend fun refreshAvatars(force: Boolean = false) {
        hydrateFromCacheIfNeeded()
        ensureMemberAccessObserver()
        if (force || isRefreshDue(lastStandardRefresh)) {
            fetchStandardCatalog()
        }
        if (hasMemberAccess && (force || isRefreshDue(lastMemberRefresh))) {
            fetchMemberCatalog()
        }
    }

    private fun isRefreshDue(lastRefresh: TimeMark?): Boolean =
        lastRefresh == null || lastRefresh.elapsedNow() >= AvatarCatalogRefreshInterval

    private fun hydrateFromCacheIfNeeded() {
        if (cacheHydrated) return
        cacheHydrated = true
        standardCatalog = bundledAvatars
        standardLoaded = true
        publishCatalog()

        val payload = AvatarStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) return

        val stored = runCatching {
            json.decodeFromString<StoredAvatarCatalogPayload>(payload)
        }.getOrNull() ?: return

        standardCatalog = bundledAvatars
        memberCatalogMetadata = stored.memberItems
        memberCatalog = memberCatalogMetadata
            .mapNotNull(::loadCachedMemberAvatar)
            .sortedWith(compareBy({ it.category }, { it.sortOrder }))
        standardLoaded = standardCatalog.isNotEmpty()
        publishCatalog()
    }

    private fun ensureMemberAccessObserver() {
        if (accessObserverStarted) return
        accessObserverStarted = true
        MemberAccessRepository.ensureStarted()
        hasMemberAccess = MemberAccessRepository.access.value.entitlements
            .includes(CosmeticEntitlement.PROFILE_AVATARS)
        publishCatalog()
        if (hasMemberAccess) scope.launch { fetchMemberCatalog() }
        scope.launch {
            MemberAccessRepository.access.collectLatest { access ->
                val nextAccess = access.entitlements.includes(CosmeticEntitlement.PROFILE_AVATARS)
                if (nextAccess == hasMemberAccess) return@collectLatest
                hasMemberAccess = nextAccess
                if (nextAccess) {
                    fetchMemberCatalog()
                } else {
                    publishCatalog()
                }
            }
        }
    }

    /**
     * Forbidden Video: 30 cartoon people (Avataaars style), served by forbiddentv.com/avatars,
     * then the first set (hidden from the picker, still shown for profiles that use one).
     * Same ids and pictures as the TV app.
     */
    private val bundledAvatars: List<AvatarCatalogItem> by lazy { newAvatars + cartoonAvatars + legacyAvatarList }

    /** 30 3D characters (Microsoft Fluent Emoji, MIT), served by forbiddentv.com/avatars/3d. */
    private val newAvatars = listOf(
        AvatarCatalogItem(id = "fv-3d-superman", displayName = "Hero", category = "3d", sortOrder = 0, bgColor = "#2E7D32", localImageUrl = "https://forbiddentv.com/avatars/3d/superman.png"),
        AvatarCatalogItem(id = "fv-3d-wonder", displayName = "Wonder", category = "3d", sortOrder = 1, bgColor = "#5E35B1", localImageUrl = "https://forbiddentv.com/avatars/3d/wonder.png"),
        AvatarCatalogItem(id = "fv-3d-rocket", displayName = "Rocket", category = "3d", sortOrder = 2, bgColor = "#1565C0", localImageUrl = "https://forbiddentv.com/avatars/3d/rocket.png"),
        AvatarCatalogItem(id = "fv-3d-nova", displayName = "Nova", category = "3d", sortOrder = 3, bgColor = "#AD1457", localImageUrl = "https://forbiddentv.com/avatars/3d/nova.png"),
        AvatarCatalogItem(id = "fv-3d-merlin", displayName = "Merlin", category = "3d", sortOrder = 4, bgColor = "#EF6C00", localImageUrl = "https://forbiddentv.com/avatars/3d/merlin.png"),
        AvatarCatalogItem(id = "fv-3d-raven", displayName = "Raven", category = "3d", sortOrder = 5, bgColor = "#00838F", localImageUrl = "https://forbiddentv.com/avatars/3d/raven.png"),
        AvatarCatalogItem(id = "fv-3d-shadow", displayName = "Shadow", category = "3d", sortOrder = 6, bgColor = "#6D4C41", localImageUrl = "https://forbiddentv.com/avatars/3d/shadow.png"),
        AvatarCatalogItem(id = "fv-3d-chef", displayName = "Chef", category = "3d", sortOrder = 7, bgColor = "#C62828", localImageUrl = "https://forbiddentv.com/avatars/3d/chef.png"),
        AvatarCatalogItem(id = "fv-3d-cookie", displayName = "Cookie", category = "3d", sortOrder = 8, bgColor = "#283593", localImageUrl = "https://forbiddentv.com/avatars/3d/cookie.png"),
        AvatarCatalogItem(id = "fv-3d-sherlock", displayName = "Sherlock", category = "3d", sortOrder = 9, bgColor = "#558B2F", localImageUrl = "https://forbiddentv.com/avatars/3d/sherlock.png"),
        AvatarCatalogItem(id = "fv-3d-sleuth", displayName = "Sleuth", category = "3d", sortOrder = 10, bgColor = "#2E7D32", localImageUrl = "https://forbiddentv.com/avatars/3d/sleuth.png"),
        AvatarCatalogItem(id = "fv-3d-blaze", displayName = "Blaze", category = "3d", sortOrder = 11, bgColor = "#5E35B1", localImageUrl = "https://forbiddentv.com/avatars/3d/blaze.png"),
        AvatarCatalogItem(id = "fv-3d-skye", displayName = "Skye", category = "3d", sortOrder = 12, bgColor = "#1565C0", localImageUrl = "https://forbiddentv.com/avatars/3d/skye.png"),
        AvatarCatalogItem(id = "fv-3d-maverick", displayName = "Maverick", category = "3d", sortOrder = 13, bgColor = "#AD1457", localImageUrl = "https://forbiddentv.com/avatars/3d/maverick.png"),
        AvatarCatalogItem(id = "fv-3d-curie", displayName = "Curie", category = "3d", sortOrder = 14, bgColor = "#EF6C00", localImageUrl = "https://forbiddentv.com/avatars/3d/curie.png"),
        AvatarCatalogItem(id = "fv-3d-byte", displayName = "Byte", category = "3d", sortOrder = 15, bgColor = "#00838F", localImageUrl = "https://forbiddentv.com/avatars/3d/byte.png"),
        AvatarCatalogItem(id = "fv-3d-pixel", displayName = "Pixel", category = "3d", sortOrder = 16, bgColor = "#6D4C41", localImageUrl = "https://forbiddentv.com/avatars/3d/pixel.png"),
        AvatarCatalogItem(id = "fv-3d-crooner", displayName = "Crooner", category = "3d", sortOrder = 17, bgColor = "#C62828", localImageUrl = "https://forbiddentv.com/avatars/3d/crooner.png"),
        AvatarCatalogItem(id = "fv-3d-diva", displayName = "Diva", category = "3d", sortOrder = 18, bgColor = "#283593", localImageUrl = "https://forbiddentv.com/avatars/3d/diva.png"),
        AvatarCatalogItem(id = "fv-3d-dracula", displayName = "Count", category = "3d", sortOrder = 19, bgColor = "#558B2F", localImageUrl = "https://forbiddentv.com/avatars/3d/dracula.png"),
        AvatarCatalogItem(id = "fv-3d-vamp", displayName = "Vamp", category = "3d", sortOrder = 20, bgColor = "#2E7D32", localImageUrl = "https://forbiddentv.com/avatars/3d/vamp.png"),
        AvatarCatalogItem(id = "fv-3d-zed", displayName = "Zed", category = "3d", sortOrder = 21, bgColor = "#5E35B1", localImageUrl = "https://forbiddentv.com/avatars/3d/zed.png"),
        AvatarCatalogItem(id = "fv-3d-zara", displayName = "Zara", category = "3d", sortOrder = 22, bgColor = "#1565C0", localImageUrl = "https://forbiddentv.com/avatars/3d/zara.png"),
        AvatarCatalogItem(id = "fv-3d-prince", displayName = "Prince", category = "3d", sortOrder = 23, bgColor = "#AD1457", localImageUrl = "https://forbiddentv.com/avatars/3d/prince.png"),
        AvatarCatalogItem(id = "fv-3d-princess", displayName = "Princess", category = "3d", sortOrder = 24, bgColor = "#EF6C00", localImageUrl = "https://forbiddentv.com/avatars/3d/princess.png"),
        AvatarCatalogItem(id = "fv-3d-ivy", displayName = "Ivy", category = "3d", sortOrder = 25, bgColor = "#00838F", localImageUrl = "https://forbiddentv.com/avatars/3d/ivy.png"),
        AvatarCatalogItem(id = "fv-3d-legolas", displayName = "Leaf", category = "3d", sortOrder = 26, bgColor = "#6D4C41", localImageUrl = "https://forbiddentv.com/avatars/3d/legolas.png"),
        AvatarCatalogItem(id = "fv-3d-flame", displayName = "Flame", category = "3d", sortOrder = 27, bgColor = "#C62828", localImageUrl = "https://forbiddentv.com/avatars/3d/flame.png"),
        AvatarCatalogItem(id = "fv-3d-villain", displayName = "Villain", category = "3d", sortOrder = 28, bgColor = "#283593", localImageUrl = "https://forbiddentv.com/avatars/3d/villain.png"),
        AvatarCatalogItem(id = "fv-3d-santa", displayName = "Santa", category = "3d", sortOrder = 29, bgColor = "#558B2F", localImageUrl = "https://forbiddentv.com/avatars/3d/santa.png")
    )

    /** The cartoon-people set (Dec 17): hidden from the picker, still shown for profiles that use one. */
    private val cartoonAvatars = listOf(
        AvatarCatalogItem(id = "fv-p-ace", displayName = "Ace", category = "people", sortOrder = 0, bgColor = "#B6E3F4", localImageUrl = "https://forbiddentv.com/avatars/ace.png"),
        AvatarCatalogItem(id = "fv-p-buddy", displayName = "Buddy", category = "people", sortOrder = 1, bgColor = "#C0AEDE", localImageUrl = "https://forbiddentv.com/avatars/buddy.png"),
        AvatarCatalogItem(id = "fv-p-champ", displayName = "Champ", category = "people", sortOrder = 2, bgColor = "#D1D4F9", localImageUrl = "https://forbiddentv.com/avatars/champ.png"),
        AvatarCatalogItem(id = "fv-p-dash", displayName = "Dash", category = "people", sortOrder = 3, bgColor = "#FFD5DC", localImageUrl = "https://forbiddentv.com/avatars/dash.png"),
        AvatarCatalogItem(id = "fv-p-echo", displayName = "Echo", category = "people", sortOrder = 4, bgColor = "#FFDFBF", localImageUrl = "https://forbiddentv.com/avatars/echo.png"),
        AvatarCatalogItem(id = "fv-p-flash", displayName = "Flash", category = "people", sortOrder = 5, bgColor = "#A7F3D0", localImageUrl = "https://forbiddentv.com/avatars/flash.png"),
        AvatarCatalogItem(id = "fv-p-gigi", displayName = "Gigi", category = "people", sortOrder = 6, bgColor = "#FDE68A", localImageUrl = "https://forbiddentv.com/avatars/gigi.png"),
        AvatarCatalogItem(id = "fv-p-happy", displayName = "Happy", category = "people", sortOrder = 7, bgColor = "#FECACA", localImageUrl = "https://forbiddentv.com/avatars/happy.png"),
        AvatarCatalogItem(id = "fv-p-ivy", displayName = "Ivy", category = "people", sortOrder = 8, bgColor = "#BAE6FD", localImageUrl = "https://forbiddentv.com/avatars/ivy.png"),
        AvatarCatalogItem(id = "fv-p-jazz", displayName = "Jazz", category = "people", sortOrder = 9, bgColor = "#DDD6FE", localImageUrl = "https://forbiddentv.com/avatars/jazz.png"),
        AvatarCatalogItem(id = "fv-p-kiki", displayName = "Kiki", category = "people", sortOrder = 10, bgColor = "#B6E3F4", localImageUrl = "https://forbiddentv.com/avatars/kiki.png"),
        AvatarCatalogItem(id = "fv-p-lucky", displayName = "Lucky", category = "people", sortOrder = 11, bgColor = "#C0AEDE", localImageUrl = "https://forbiddentv.com/avatars/lucky.png"),
        AvatarCatalogItem(id = "fv-p-mojo", displayName = "Mojo", category = "people", sortOrder = 12, bgColor = "#D1D4F9", localImageUrl = "https://forbiddentv.com/avatars/mojo.png"),
        AvatarCatalogItem(id = "fv-p-nova", displayName = "Nova", category = "people", sortOrder = 13, bgColor = "#FFD5DC", localImageUrl = "https://forbiddentv.com/avatars/nova.png"),
        AvatarCatalogItem(id = "fv-p-ozzy", displayName = "Ozzy", category = "people", sortOrder = 14, bgColor = "#FFDFBF", localImageUrl = "https://forbiddentv.com/avatars/ozzy.png"),
        AvatarCatalogItem(id = "fv-p-pixie", displayName = "Pixie", category = "people", sortOrder = 15, bgColor = "#A7F3D0", localImageUrl = "https://forbiddentv.com/avatars/pixie.png"),
        AvatarCatalogItem(id = "fv-p-quinn", displayName = "Quinn", category = "people", sortOrder = 16, bgColor = "#FDE68A", localImageUrl = "https://forbiddentv.com/avatars/quinn.png"),
        AvatarCatalogItem(id = "fv-p-rio", displayName = "Rio", category = "people", sortOrder = 17, bgColor = "#FECACA", localImageUrl = "https://forbiddentv.com/avatars/rio.png"),
        AvatarCatalogItem(id = "fv-p-sunny", displayName = "Sunny", category = "people", sortOrder = 18, bgColor = "#BAE6FD", localImageUrl = "https://forbiddentv.com/avatars/sunny.png"),
        AvatarCatalogItem(id = "fv-p-tiger", displayName = "Tiger", category = "people", sortOrder = 19, bgColor = "#DDD6FE", localImageUrl = "https://forbiddentv.com/avatars/tiger.png"),
        AvatarCatalogItem(id = "fv-p-uno", displayName = "Uno", category = "people", sortOrder = 20, bgColor = "#B6E3F4", localImageUrl = "https://forbiddentv.com/avatars/uno.png"),
        AvatarCatalogItem(id = "fv-p-vibe", displayName = "Vibe", category = "people", sortOrder = 21, bgColor = "#C0AEDE", localImageUrl = "https://forbiddentv.com/avatars/vibe.png"),
        AvatarCatalogItem(id = "fv-p-wiz", displayName = "Wiz", category = "people", sortOrder = 22, bgColor = "#D1D4F9", localImageUrl = "https://forbiddentv.com/avatars/wiz.png"),
        AvatarCatalogItem(id = "fv-p-yoyo", displayName = "Yoyo", category = "people", sortOrder = 23, bgColor = "#FFD5DC", localImageUrl = "https://forbiddentv.com/avatars/yoyo.png"),
        AvatarCatalogItem(id = "fv-p-ziggy", displayName = "Ziggy", category = "people", sortOrder = 24, bgColor = "#FFDFBF", localImageUrl = "https://forbiddentv.com/avatars/ziggy.png"),
        AvatarCatalogItem(id = "fv-p-bubbles", displayName = "Bubbles", category = "people", sortOrder = 25, bgColor = "#A7F3D0", localImageUrl = "https://forbiddentv.com/avatars/bubbles.png"),
        AvatarCatalogItem(id = "fv-p-rocket", displayName = "Rocket", category = "people", sortOrder = 26, bgColor = "#FDE68A", localImageUrl = "https://forbiddentv.com/avatars/rocket.png"),
        AvatarCatalogItem(id = "fv-p-sparky", displayName = "Sparky", category = "people", sortOrder = 27, bgColor = "#FECACA", localImageUrl = "https://forbiddentv.com/avatars/sparky.png"),
        AvatarCatalogItem(id = "fv-p-peanut", displayName = "Peanut", category = "people", sortOrder = 28, bgColor = "#BAE6FD", localImageUrl = "https://forbiddentv.com/avatars/peanut.png"),
        AvatarCatalogItem(id = "fv-p-blaze", displayName = "Blaze", category = "people", sortOrder = 29, bgColor = "#DDD6FE", localImageUrl = "https://forbiddentv.com/avatars/blaze.png")
    )

    private val legacyAvatarList = listOf(
        AvatarCatalogItem(id = "fv-anime-blaze", displayName = "Blaze", category = "anime", sortOrder = 0, bgColor = "#3A2A5A", localImageUrl = "file:///android_asset/avatars/anime-blaze.webp"),
        AvatarCatalogItem(id = "fv-anime-kiko", displayName = "Kiko", category = "anime", sortOrder = 1, bgColor = "#3A2A5A", localImageUrl = "file:///android_asset/avatars/anime-kiko.webp"),
        AvatarCatalogItem(id = "fv-anime-shade", displayName = "Shade", category = "anime", sortOrder = 2, bgColor = "#3A2A5A", localImageUrl = "file:///android_asset/avatars/anime-shade.webp"),
        AvatarCatalogItem(id = "fv-anime-mecha", displayName = "Vex", category = "anime", sortOrder = 3, bgColor = "#3A2A5A", localImageUrl = "file:///android_asset/avatars/anime-mecha.webp"),
        AvatarCatalogItem(id = "fv-anim-fox", displayName = "Rusty Fox", category = "animation", sortOrder = 4, bgColor = "#2A4A1A", localImageUrl = "file:///android_asset/avatars/anim-fox.webp"),
        AvatarCatalogItem(id = "fv-anim-bear", displayName = "Bramble", category = "animation", sortOrder = 5, bgColor = "#2A4A1A", localImageUrl = "file:///android_asset/avatars/anim-bear.webp"),
        AvatarCatalogItem(id = "fv-anim-cat", displayName = "Mochi", category = "animation", sortOrder = 6, bgColor = "#2A4A1A", localImageUrl = "file:///android_asset/avatars/anim-cat.webp"),
        AvatarCatalogItem(id = "fv-anim-bot", displayName = "Bolt Bot", category = "animation", sortOrder = 7, bgColor = "#2A4A1A", localImageUrl = "file:///android_asset/avatars/anim-bot.webp"),
        AvatarCatalogItem(id = "fv-movie-astronaut", displayName = "Nova", category = "movie", sortOrder = 8, bgColor = "#2A2A3A", localImageUrl = "file:///android_asset/avatars/movie-astronaut.webp"),
        AvatarCatalogItem(id = "fv-movie-detective", displayName = "Marlowe", category = "movie", sortOrder = 9, bgColor = "#2A2A3A", localImageUrl = "file:///android_asset/avatars/movie-detective.webp"),
        AvatarCatalogItem(id = "fv-movie-wizard", displayName = "Thorne", category = "movie", sortOrder = 10, bgColor = "#2A2A3A", localImageUrl = "file:///android_asset/avatars/movie-wizard.webp"),
        AvatarCatalogItem(id = "fv-movie-pirate", displayName = "Captain Grim", category = "movie", sortOrder = 11, bgColor = "#2A2A3A", localImageUrl = "file:///android_asset/avatars/movie-pirate.webp"),
        AvatarCatalogItem(id = "fv-movie-vamp", displayName = "Count Velour", category = "movie", sortOrder = 12, bgColor = "#2A2A3A", localImageUrl = "file:///android_asset/avatars/movie-vamp.webp"),
        AvatarCatalogItem(id = "fv-tv-zombie", displayName = "Gus", category = "tv", sortOrder = 13, bgColor = "#2A3A2A", localImageUrl = "file:///android_asset/avatars/tv-zombie.webp"),
        AvatarCatalogItem(id = "fv-tv-alien", displayName = "Zib", category = "tv", sortOrder = 14, bgColor = "#2A3A2A", localImageUrl = "file:///android_asset/avatars/tv-alien.webp"),
        AvatarCatalogItem(id = "fv-tv-chef", displayName = "Chef Remy", category = "tv", sortOrder = 15, bgColor = "#2A3A2A", localImageUrl = "file:///android_asset/avatars/tv-chef.webp"),
        AvatarCatalogItem(id = "fv-tv-rocker", displayName = "Riff", category = "tv", sortOrder = 16, bgColor = "#2A3A2A", localImageUrl = "file:///android_asset/avatars/tv-rocker.webp"),
        AvatarCatalogItem(id = "fv-game-knight", displayName = "Sir Gravel", category = "gaming", sortOrder = 17, bgColor = "#3A2A1A", localImageUrl = "file:///android_asset/avatars/game-knight.webp"),
        AvatarCatalogItem(id = "fv-game-gamer", displayName = "Pixel", category = "gaming", sortOrder = 18, bgColor = "#3A2A1A", localImageUrl = "file:///android_asset/avatars/game-gamer.webp"),
        AvatarCatalogItem(id = "fv-game-slime", displayName = "Gloop", category = "gaming", sortOrder = 19, bgColor = "#3A2A1A", localImageUrl = "file:///android_asset/avatars/game-slime.webp"),
        AvatarCatalogItem(id = "fv-game-ghost", displayName = "Boo-8", category = "gaming", sortOrder = 20, bgColor = "#3A2A1A", localImageUrl = "file:///android_asset/avatars/game-ghost.webp"),
        AvatarCatalogItem(id = "fv-game-ninja", displayName = "Kage", category = "gaming", sortOrder = 21, bgColor = "#3A2A1A", localImageUrl = "file:///android_asset/avatars/game-ninja.webp"),
        AvatarCatalogItem(id = "fv-game-crown", displayName = "Queen Byte", category = "gaming", sortOrder = 22, bgColor = "#3A2A1A", localImageUrl = "file:///android_asset/avatars/game-crown.webp")
    )

    private suspend fun fetchStandardCatalog() {
        standardCatalog = bundledAvatars
        standardLoaded = true
        lastStandardRefresh = TimeSource.Monotonic.markNow()
        publishCatalog()
        if (bundledAvatars.isNotEmpty()) return
        if (standardFetchInFlight) return
        standardFetchInFlight = true
        try {
            val result = SupabaseProvider.client.postgrest.rpc("get_avatar_catalog")
            val items = result.decodeList<AvatarCatalogItem>()
            standardCatalog = items.filter { it.isActive }.sortedWith(
                compareBy({ it.category }, { it.sortOrder }),
            )
            standardLoaded = true
            lastStandardRefresh = TimeSource.Monotonic.markNow()
            publishCatalog()
            saveCachedCatalog()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.e(error) { "Failed to fetch avatar catalog" }
        } finally {
            standardFetchInFlight = false
        }
    }

    private suspend fun fetchMemberCatalog() {
        if (memberFetchInFlight) return
        memberFetchInFlight = true
        try {
            val remote = SupabaseProvider.client.postgrest
                .rpc("get_member_profile_avatar_catalog")
                .decodeList<MemberAvatarCatalogItem>()
            lastMemberRefresh = TimeSource.Monotonic.markNow()
            memberCatalogMetadata = remote
            saveCachedCatalog()
            memberCatalog = coroutineScope {
                remote.map { item ->
                    async { loadMemberAvatar(item) }
                }.awaitAll().filterNotNull()
            }.sortedWith(compareBy({ it.category }, { it.sortOrder }))
            publishCatalog()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Unable to load supporter avatar catalog" }
        } finally {
            memberFetchInFlight = false
        }
    }

    private suspend fun loadMemberAvatar(item: MemberAvatarCatalogItem): AvatarCatalogItem? {
        return try {
            val cacheKey = memberAvatarCacheKey(item)
            val localImageUrl = MemberAssetStorage.loadProfileAvatar(cacheKey)
                ?: SupabaseProvider.client.storage[MemberAvatarBucket]
                    .downloadAuthenticated(item.storagePath)
                    .let { bytes -> MemberAssetStorage.saveProfileAvatar(cacheKey, bytes) }
                ?: return null
            item.toAvatarCatalogItem(localImageUrl)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.w(error) { "Unable to load supporter avatar ${item.id}" }
            null
        }
    }

    private fun loadCachedMemberAvatar(item: MemberAvatarCatalogItem): AvatarCatalogItem? {
        val localImageUrl = MemberAssetStorage.loadProfileAvatar(memberAvatarCacheKey(item)) ?: return null
        return item.toAvatarCatalogItem(localImageUrl)
    }

    private fun memberAvatarCacheKey(item: MemberAvatarCatalogItem): String {
        val extension = item.storagePath.substringAfterLast('.', "img")
            .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
            ?: "img"
        return "${item.id}-v${item.assetVersion}.$extension"
    }

    private fun MemberAvatarCatalogItem.toAvatarCatalogItem(localImageUrl: String): AvatarCatalogItem =
        AvatarCatalogItem(
            id = id,
            displayName = displayName,
            storagePath = storagePath,
            category = category,
            sortOrder = sortOrder,
            bgColor = bgColor,
            localImageUrl = localImageUrl,
            memberOnly = true,
        )

    private fun saveCachedCatalog() {
        AvatarStorage.savePayload(
            json.encodeToString(
                StoredAvatarCatalogPayload(
                    items = standardCatalog,
                    memberItems = memberCatalogMetadata,
                ),
            ),
        )
    }

    private fun publishCatalog() {
        _avatars.value = availableAvatarCatalog(
            standardCatalog = standardCatalog,
            memberCatalog = memberCatalog,
            hasMemberAccess = hasMemberAccess,
        )
    }
}
