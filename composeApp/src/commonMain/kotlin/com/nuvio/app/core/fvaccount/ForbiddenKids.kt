package com.nuvio.app.core.fvaccount

import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Forbidden Video kids profiles, same rules as the TV app (KidsContentFilter there):
 *
 *  Age group       | Movies        | TV shows
 *  Ages 0–4  (3)   | G             | TV-Y
 *  Ages 4–6  (5)   | G             | TV-Y, TV-G
 *  Ages 6–9  (8)   | G, PG         | TV-Y, TV-G, TV-Y7
 *  Tweens    (11)  | G, PG, PG-13  | TV-Y, TV-G, TV-Y7, TV-PG
 *
 * A profile's kids age is set on the TV (or the phone) and kept with the profile on the account.
 * Catalogs come from the website, which filters by age; anything without a rating is hidden.
 */
object ForbiddenKids {
    private const val KEY_AGES = "kids_ages"

    /** Kids age group of the active profile, or null for a grown-up profile. */
    fun activeAge(): Int? = ageFor(ProfileRepository.activeProfileId)

    fun ageFor(profileId: Int): Int? =
        loadAges()[profileId]?.let { groupAge(it) }

    fun saveAges(ages: Map<Int, Int>) {
        FvStorage.putString(KEY_AGES, buildJsonObject { ages.forEach { (k, v) -> put(k.toString(), v) } }.toString())
    }

    fun setAge(profileId: Int, age: Int?) {
        val ages = loadAges().toMutableMap()
        if (age == null) ages.remove(profileId) else ages[profileId] = groupAge(age)
        saveAges(ages)
    }

    fun loadAges(): Map<Int, Int> {
        val raw = FvStorage.getString(KEY_AGES) ?: return emptyMap()
        return runCatching {
            ForbiddenAccount.json.parseToJsonElement(raw).jsonObject.mapNotNull { (k, v) ->
                val id = k.toIntOrNull() ?: return@mapNotNull null
                val age = v.jsonPrimitive.contentOrNull?.toIntOrNull() ?: return@mapNotNull null
                id to age
            }.toMap()
        }.getOrElse { emptyMap() }
    }

    fun groupAge(age: Int): Int = when {
        age <= 3 -> 3
        age <= 5 -> 5
        age <= 9 -> 8
        else -> 11
    }

    val groups: List<Pair<Int, String>> = listOf(
        3 to "Ages 0–4",
        5 to "Ages 4–6",
        8 to "Ages 6–9",
        11 to "Tweens (10–12)",
    )

    fun label(age: Int): String = groups.first { it.first == groupAge(age) }.second

    private fun minimumAge(rating: String?): Int? = when (rating?.trim()?.uppercase()?.replace(' ', '-')) {
        "G", "TV-Y" -> 0
        "TV-G" -> 4
        "TV-Y7", "TV-Y7-FV", "PG" -> 6
        "TV-PG", "PG-13" -> 10
        "TV-14" -> 14
        "R", "TV-MA" -> 17
        "NC-17" -> 18
        else -> null
    }

    fun isAllowed(rating: String?, age: Int): Boolean {
        val min = minimumAge(rating) ?: return false
        return min <= groupAge(age)
    }

    private val siteCatalogsBase = "${ForbiddenAccount.SITE}/catalogs/"

    fun isSiteCatalog(manifestUrl: String): Boolean =
        manifestUrl.startsWith(siteCatalogsBase, ignoreCase = true)

    /** For kids: other addons' catalogs come from the website's age-filtered popular / top lists. */
    fun kidsCatalogFor(manifestUrl: String, type: String, catalogId: String): Pair<String, String> {
        if (isSiteCatalog(manifestUrl)) return manifestUrl to catalogId
        // Same rows as a grown-up profile: Popular, New, Featured and Last videos (Cinemeta ids
        // top / year / imdbRating / last-videos), each from the matching age-filtered website list.
        val id = catalogId.lowercase()
        val list = when {
            ("last" in id && "video" in id) || "calendar" in id || "recent" in id -> "recent"
            "popular" in id -> "popular"
            "featured" in id || "imdbrating" in id || "rated" in id || "best" in id -> "top"
            "new" in id || "year" in id || "latest" in id -> "new"
            id == "top" -> "popular"
            "top" in id -> "top"
            else -> "popular"
        }
        return "${siteCatalogsBase}manifest.json" to "fv-$list-$type"
    }
}
