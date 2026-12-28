package com.nuvio.app.features.home

import com.nuvio.app.features.addons.ManagedAddon
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.catalog.fetchCatalogPage
import com.nuvio.app.core.poster.CustomPosterUrlRepository
import com.nuvio.app.core.poster.reapplyCustomPosterUrls
import com.nuvio.app.core.poster.withCustomPosterUrls
import com.nuvio.app.features.collection.Collection
import com.nuvio.app.features.collection.CollectionRepository
import com.nuvio.app.features.collection.CollectionSource
import com.nuvio.app.features.collection.TmdbCollectionSourceResolver
import com.nuvio.app.features.collection.catalogRouteKey
import com.nuvio.app.features.collection.findCollectionCatalog
import com.nuvio.app.features.servers.ServerCatalog
import com.nuvio.app.features.trakt.TraktPublicListSourceResolver
import com.nuvio.app.features.watchprogress.CurrentDateProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.random.Random

object HomeRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private var activeRequestKey: String? = null
    private var currentRequestKey: String? = null
    private var currentDefinitions: List<HomeCatalogDefinition> = emptyList()
    private var cachedSections: Map<String, HomeCatalogSection> = emptyMap()
    private var cachedCollectionHeroItems: List<MetaPreview> = emptyList()
    private var collectionHeroJob: Job? = null
    private var collectionHeroRequestKey: String? = null
    private var lastPublishedCatalogHeroEmpty: Boolean = true
    private var lastErrorMessage: String? = null

    fun refresh(
        addons: List<ManagedAddon>,
        force: Boolean = false,
        definitions: List<HomeCatalogDefinition>? = null,
    ) {
        val activeAddons = addons.enabledAddons()
        val requests = definitions ?: buildHomeCatalogDefinitions(activeAddons)
        currentDefinitions = requests
        val requestCacheKeys = requests.mapTo(mutableSetOf(), HomeCatalogDefinition::cacheKey)
        cachedSections = cachedSections.filterKeys(requestCacheKeys::contains)
        val requestKey = requests.joinToString(separator = "|", transform = HomeCatalogDefinition::cacheKey)
        currentRequestKey = requestKey

        if (!force && activeRequestKey == requestKey && _uiState.value.isLoading) return
        activeRequestKey = requestKey

        if (requests.isEmpty()) {
            activeJob?.cancel()
            activeJob = null
            activeRequestKey = null
            cachedSections = emptyMap()
            lastErrorMessage = null
            publishCurrentState(
                isLoading = false,
                requestKey = requestKey,
            )
            ensureCollectionHeroFallback(
                addons = activeAddons,
                forceRefresh = force,
                refreshSources = true,
                requestKey = requestKey,
            )
            return
        }

        activeJob?.cancel()
        _uiState.update { it.copy(isLoading = true, errorMessage = null) }
        activeJob = scope.launch {
            val settingsSnapshot = HomeCatalogSettingsRepository.snapshot()
            val prioritizedRequests = prioritizeDefinitions(
                definitions = requests,
                snapshot = settingsSnapshot,
            )
            val loadedSections = linkedMapOf<String, HomeCatalogSection>().apply {
                putAll(cachedSections)
            }
            val heroSourceKeys = prioritizedRequests
                .filter { definition ->
                    settingsSnapshot.heroEnabled &&
                        settingsSnapshot.preferences[definition.key]?.heroSourceEnabled != false
                }
                .mapTo(mutableSetOf(), HomeCatalogDefinition::cacheKey)
            val attemptedKeys = mutableSetOf<String>()
            var heroSourcesPublished = false
            var firstErrorMessage: String? = null
            var batchIndex = 0

            prioritizedRequests.chunked(HOME_CATALOG_FETCH_BATCH_SIZE).forEach { batch ->
                if (activeRequestKey != requestKey) return@launch
                val results = batch.map { request ->
                    async {
                        request to runCatching {
                            request.toSection(forceRefresh = force)
                        }
                    }
                }.awaitAll()

                if (activeRequestKey != requestKey) return@launch

                results.mapNotNull { (request, result) ->
                    result.getOrNull()?.let { section -> request.cacheKey to section }
                }.forEach { (cacheKey, section) ->
                    loadedSections[cacheKey] = section
                }
                if (firstErrorMessage == null) {
                    firstErrorMessage = results.firstNotNullOfOrNull { (_, result) ->
                        result.exceptionOrNull()?.message
                    }
                }
                batch.mapTo(attemptedKeys, HomeCatalogDefinition::cacheKey)
                val heroSourcesResolved = attemptedKeys.containsAll(heroSourceKeys)
                cachedSections = loadedSections.toMap()
                lastErrorMessage = firstErrorMessage
                if (
                    batchIndex == 0 ||
                    (batchIndex + 1) % HOME_CATALOG_PUBLISH_INTERVAL == 0 ||
                    (heroSourcesResolved && !heroSourcesPublished)
                ) {
                    publishCurrentState(
                        isLoading = true,
                        requestKey = requestKey,
                        heroSourcesResolved = heroSourcesResolved,
                    )
                    heroSourcesPublished = heroSourcesResolved
                }
                batchIndex++
            }

            if (activeRequestKey != requestKey) return@launch

            cachedSections = loadedSections.toMap()
            lastErrorMessage = firstErrorMessage
            activeRequestKey = null
            publishCurrentState(
                isLoading = false,
                requestKey = requestKey,
            )
            ensureCollectionHeroFallback(
                addons = activeAddons,
                forceRefresh = force,
                refreshSources = true,
                requestKey = requestKey,
            )
        }
    }

    fun applyCurrentSettings() {
        publishCurrentState(
            isLoading = _uiState.value.isLoading,
            requestKey = currentRequestKey,
        )
        ensureCollectionHeroFallback(
            addons = AddonRepository.uiState.value.addons.enabledAddons(),
            forceRefresh = false,
            refreshSources = false,
            requestKey = currentRequestKey,
        )
    }

    fun clear() {
        activeJob?.cancel()
        activeJob = null
        activeRequestKey = null
        currentRequestKey = null
        currentDefinitions = emptyList()
        cachedSections = emptyMap()
        cachedCollectionHeroItems = emptyList()
        collectionHeroJob?.cancel()
        collectionHeroJob = null
        collectionHeroRequestKey = null
        lastPublishedCatalogHeroEmpty = true
        lastErrorMessage = null
        _uiState.value = HomeUiState()
    }

    private fun publishCurrentState(
        isLoading: Boolean,
        requestKey: String?,
        heroSourcesResolved: Boolean = !isLoading,
    ) {
        val snapshot = HomeCatalogSettingsRepository.snapshot()
        val preferences = snapshot.preferences
        val todayIsoDate = if (snapshot.hideUnreleasedContent) CurrentDateProvider.todayIsoDate() else null
        CustomPosterUrlRepository.ensureLoaded()
        val posterPattern = CustomPosterUrlRepository.patternForScreen(com.nuvio.app.core.poster.CustomPosterScreen.HOME)
        fun HomeCatalogSection.withReleaseFilter(): HomeCatalogSection =
            if (todayIsoDate == null) this else filterReleasedItems(todayIsoDate)
        fun HomeCatalogSection.withPosterOverlay(): HomeCatalogSection =
            copy(items = items.reapplyCustomPosterUrls(posterPattern))

        val sections = currentDefinitions
            .sortedWith(compareBy({ it.weekRowRank() }, { preferences[it.key]?.order ?: Int.MAX_VALUE }))
            .mapNotNull { definition ->
                val preference = preferences[definition.key]
                // Forbidden Video: the Top 20 and streaming-service rows show on every account,
                // whatever was saved for them.
                if (preference?.enabled == false && definition.weekRowRank() >= 1000) return@mapNotNull null
                // Forbidden Video: kids profiles show only the website's kids rows (fvk-*); grown-up
                // profiles never do, and the streaming catalogs only feed the previews on top.
                if (!definition.isRowForActiveProfile()) return@mapNotNull null

                val section = cachedSections[definition.cacheKey]
                    ?.withPosterOverlay()
                    ?.withReleaseFilter()
                    ?: return@mapNotNull null
                if (section.items.isEmpty()) return@mapNotNull null
                val customTitle = preference?.customTitle.orEmpty()
                section.copy(
                    title = customTitle.ifBlank { definition.titleFor(snapshot.showCatalogType) },
                )
            }

        if (snapshot.heroEnabled && !heroSourcesResolved) {
            _uiState.value = HomeUiState(
                isLoading = isLoading,
                heroItems = _uiState.value.heroItems,
                sections = sections,
                errorMessage = if (sections.isEmpty()) lastErrorMessage else null,
            )
            return
        }

        val catalogHeroItems = if (snapshot.heroEnabled) {
            val heroRandom = Random((requestKey?.hashCode() ?: 0).absoluteValue + 1)
            // Forbidden Video: the previews come from the website's streaming catalogs when they're
            // loaded; otherwise from the catalogs picked as hero sources.
            val kids = com.nuvio.app.core.fvaccount.ForbiddenKids.activeAge() != null
            val siteHeroSources = currentDefinitions.filter {
                com.nuvio.app.core.fvaccount.ForbiddenKids.isSiteCatalog(it.manifestUrl) &&
                    (if (kids) it.catalogId.startsWith("fvk-popular-") else !it.catalogId.startsWith("fvk-") && !it.catalogId.startsWith("fv-week-") && !it.catalogId.startsWith("fv-friends-") && !it.catalogId.startsWith("fv-networks-") && !it.catalogId.startsWith("fvnet-")) &&
                    cachedSections[it.cacheKey]?.items?.isNotEmpty() == true
            }
            siteHeroSources.ifEmpty {
                currentDefinitions.filter { definition -> preferences[definition.key]?.heroSourceEnabled != false }
            }
                .mapNotNull { definition -> cachedSections[definition.cacheKey] }
                .map { section -> section.withPosterOverlay().withReleaseFilter() }
                .flatMap { section -> section.items }
                .distinctBy { item -> "${item.type}:${item.id}" }
                .shuffled(heroRandom)
                .take(HOME_HERO_ITEM_LIMIT)
        } else {
            emptyList()
        }
        lastPublishedCatalogHeroEmpty = snapshot.heroEnabled && catalogHeroItems.isEmpty()
        val heroItems = if (snapshot.heroEnabled) {
            catalogHeroItems.ifEmpty { cachedCollectionHeroItems }
        } else {
            emptyList()
        }

        _uiState.value = HomeUiState(
            isLoading = isLoading,
            heroItems = heroItems,
            sections = sections,
            errorMessage = if (sections.isEmpty()) lastErrorMessage else null,
        )
    }

    private suspend fun HomeCatalogDefinition.toSection(forceRefresh: Boolean): HomeCatalogSection {
        serverConnectionId?.let { connectionId -> return toServerSection(connectionId) }
        CustomPosterUrlRepository.ensureLoaded()
        val pattern = CustomPosterUrlRepository.patternForScreen(com.nuvio.app.core.poster.CustomPosterScreen.HOME)
        val page = fetchCatalogPage(
            manifestUrl = manifestUrl,
            type = type,
            catalogId = catalogId,
            maxItems = when {
                catalogId.startsWith("fvk-") -> KIDS_ROW_FETCH_LIMIT
                FORBIDDEN_SERVICE_ROW.matches(catalogId) -> 300
                Regex("^fv-c[a-z]{7}-(movie|series)$").matches(catalogId) -> 100
                catalogId.startsWith("fv-week-") -> 20
                else -> HOME_CATALOG_PREVIEW_FETCH_LIMIT
            },
            forceRefresh = forceRefresh,
        )
        val items = if (pattern.isNotBlank()) {
            page.items.withCustomPosterUrls(pattern)
        } else {
            page.items
        }
        if (items.isEmpty()) {
            return HomeCatalogSection(
                key = key,
                title = defaultTitle,
                subtitle = addonName,
                addonName = addonName,
                target = CatalogTarget.Addon(
                    manifestUrl = manifestUrl,
                    contentType = type,
                    catalogId = catalogId,
                    supportsPagination = supportsPagination,
                ),
                items = emptyList(),
                availableItemCount = 0,
                hasMore = false,
            )
        }

        return HomeCatalogSection(
            key = key,
            title = defaultTitle,
            subtitle = addonName,
            addonName = addonName,
            target = CatalogTarget.Addon(
                manifestUrl = manifestUrl,
                contentType = type,
                catalogId = catalogId,
                supportsPagination = supportsPagination,
            ),
            items = items,
            availableItemCount = page.rawItemCount,
            hasMore = supportsPagination && page.nextSkip != null,
        )
    }

    private suspend fun HomeCatalogDefinition.toServerSection(connectionId: String): HomeCatalogSection {
        val target = CatalogTarget.Server(connectionId, catalogId, type)
        val page = ServerCatalog.page(target, skip = 0, limit = HOME_CATALOG_PREVIEW_FETCH_LIMIT)
        return HomeCatalogSection(
            key = key,
            title = defaultTitle,
            subtitle = addonName,
            addonName = addonName,
            target = target,
            items = page.items,
            availableItemCount = page.rawItemCount,
            hasMore = page.nextSkip != null,
        )
    }

    private fun ensureCollectionHeroFallback(
        addons: List<ManagedAddon>,
        forceRefresh: Boolean,
        refreshSources: Boolean,
        requestKey: String?,
    ) {
        if (!lastPublishedCatalogHeroEmpty) return
        val snapshot = HomeCatalogSettingsRepository.snapshot()
        if (!snapshot.heroEnabled) return
        val collections = enabledCollectionsForHero(snapshot)
        if (collections.isEmpty()) {
            cachedCollectionHeroItems = emptyList()
            collectionHeroRequestKey = null
            return
        }

        val nextRequestKey = collectionHeroRequestKey(
            collections = collections,
            addons = addons,
            snapshot = snapshot,
            requestKey = requestKey,
        )
        if (!refreshSources && collectionHeroRequestKey == nextRequestKey) return

        collectionHeroJob?.cancel()
        collectionHeroRequestKey = nextRequestKey
        cachedCollectionHeroItems = emptyList()
        publishCurrentState(
            isLoading = _uiState.value.isLoading,
            requestKey = requestKey,
        )

        collectionHeroJob = scope.launch {
            val sources = collectionHeroSources(collections)
            val sourceResults = sources.map { source ->
                async {
                    runCatching {
                        source.resolveCollectionHeroItems(
                            addons = addons,
                            forceRefresh = forceRefresh,
                        )
                    }.getOrDefault(emptyList())
                }
            }.awaitAll()
            val random = Random((nextRequestKey.hashCode()).absoluteValue + 7)
            cachedCollectionHeroItems = roundRobinCollectionHeroItems(sourceResults)
                .distinctBy { item -> item.stableKey() }
                .shuffled(random)
                .take(HOME_HERO_ITEM_LIMIT)
            publishCurrentState(
                isLoading = _uiState.value.isLoading,
                requestKey = requestKey,
            )
        }
    }

    private fun enabledCollectionsForHero(snapshot: HomeCatalogSettingsSnapshot): List<Collection> {
        val preferences = snapshot.preferences
        return CollectionRepository.collections.value
            .filter { collection ->
                collection.folders.isNotEmpty() &&
                    preferences["collection_${collection.id}"]?.enabled != false
            }
            .sortedBy { collection ->
                preferences["collection_${collection.id}"]?.order ?: Int.MAX_VALUE
            }
    }

    private fun collectionHeroSources(collections: List<Collection>): List<CollectionSource> =
        collections
            .flatMap { collection -> collection.folders }
            .flatMap { folder -> folder.resolvedSources }
            .take(HOME_COLLECTION_HERO_SOURCE_LIMIT)

    private suspend fun CollectionSource.resolveCollectionHeroItems(
        addons: List<ManagedAddon>,
        forceRefresh: Boolean,
    ): List<MetaPreview> {
        val page = when {
            isTmdb -> TmdbCollectionSourceResolver.resolve(source = this, page = 1)
            isTrakt -> TraktPublicListSourceResolver.resolve(source = this, page = 1)
            else -> {
                val catalogSource = addonCatalogSource() ?: return emptyList()
                val resolvedCatalog = addons.findCollectionCatalog(catalogSource) ?: return emptyList()
                fetchCatalogPage(
                    manifestUrl = resolvedCatalog.addon.manifestUrl,
                    type = catalogSource.type,
                    catalogId = catalogSource.catalogId,
                    genre = catalogSource.genre,
                    maxItems = HOME_COLLECTION_HERO_SOURCE_ITEM_LIMIT,
                    forceRefresh = forceRefresh,
                )
            }
        }
        val items = page.items
        return if (HomeCatalogSettingsRepository.snapshot().hideUnreleasedContent) {
            items.filterReleasedItems(CurrentDateProvider.todayIsoDate())
        } else {
            items
        }
    }

    private fun roundRobinCollectionHeroItems(sourceResults: List<List<MetaPreview>>): List<MetaPreview> {
        val iterators = sourceResults.filter { it.isNotEmpty() }.map { it.iterator() }
        if (iterators.isEmpty()) return emptyList()
        val merged = mutableListOf<MetaPreview>()
        var hasMore = true
        while (hasMore && merged.size < HOME_COLLECTION_HERO_SOURCE_LIMIT * HOME_COLLECTION_HERO_SOURCE_ITEM_LIMIT) {
            hasMore = false
            iterators.forEach { iterator ->
                if (iterator.hasNext()) {
                    merged.add(iterator.next())
                    hasMore = true
                }
            }
        }
        return merged
    }

    private fun collectionHeroRequestKey(
        collections: List<Collection>,
        addons: List<ManagedAddon>,
        snapshot: HomeCatalogSettingsSnapshot,
        requestKey: String?,
    ): String = buildString {
        append(requestKey.orEmpty())
        append("|hideUnreleased=")
        append(snapshot.hideUnreleasedContent)
        append("|collections=")
        collections.forEach { collection ->
            val preference = snapshot.preferences["collection_${collection.id}"]
            append(collection.id)
            append(":")
            append(preference?.order ?: Int.MAX_VALUE)
            append(":")
            collection.folders.forEach { folder ->
                append(folder.id)
                append("[")
                folder.resolvedSources.forEach { source ->
                    append(collectionSourceKey(source))
                    append(",")
                }
                append("]")
            }
            append(";")
        }
        append("|addons=")
        addons.forEach { addon ->
            append(addon.manifest?.id.orEmpty())
            append(":")
            append(addon.manifestUrl)
            append(":")
            append(addon.manifest?.catalogs?.size ?: 0)
            append(";")
        }
    }

    private fun collectionSourceKey(source: CollectionSource): String =
        source.catalogRouteKey()
}

private const val HOME_HERO_ITEM_LIMIT = 8
private const val HOME_COLLECTION_HERO_SOURCE_LIMIT = 6
private const val HOME_COLLECTION_HERO_SOURCE_ITEM_LIMIT = 8
// Forbidden Video: 8 rows load at a time (was 4) so Home fills faster.
private const val HOME_CATALOG_FETCH_BATCH_SIZE = 8
private const val HOME_CATALOG_PREVIEW_FETCH_LIMIT = 18
private const val KIDS_ROW_FETCH_LIMIT = 60

/**
 * Forbidden Video: which catalogs are worth loading for the active profile. Kids: only the
 * website's kids rows (fvk-*, pre-built and age-rated). Everyone else: never those; the
 * website's streaming catalogs load too, but only for the previews on top (not as rows).
 */
private fun HomeCatalogDefinition.isRowForActiveProfile(): Boolean {
    val site = com.nuvio.app.core.fvaccount.ForbiddenKids.isSiteCatalog(manifestUrl)
    return if (com.nuvio.app.core.fvaccount.ForbiddenKids.activeAge() != null) {
        site && catalogId.startsWith("fvk-")
    } else {
        // (Friends' recommendations live on the Friends tab, not Home.)
        // Grown-ups: the Top 20 rows and the premium streaming services (Netflix, HBO Max, …) are Home rows.
        // The owner picks the website rows and their order at forbiddentv.com/owner/catalogs (ForbiddenRowLayout).
        val siteRowOn = com.nuvio.app.core.fvaccount.ForbiddenRowLayout.order?.contains(catalogId)
            ?: (catalogId.startsWith("fv-week-") || FORBIDDEN_SERVICE_ROW.matches(catalogId))
        (!site || siteRowOn) && !isDebridCloudRow()
    }
}

/** Forbidden Video: the website's "Top 20 this week" rows open Home, movies then shows. */
/** Fixed Home order on every account: Top 20 movies, Top 20 shows, then each service (movies, shows). */
private fun HomeCatalogDefinition.weekRowRank(): Int {
    if (!com.nuvio.app.core.fvaccount.ForbiddenKids.isSiteCatalog(manifestUrl)) return 1000
    if (catalogId.startsWith("fv-friends-")) return 0
    com.nuvio.app.core.fvaccount.ForbiddenRowLayout.rankOf(catalogId)?.let { return 10 + it }
    if (com.nuvio.app.core.fvaccount.ForbiddenRowLayout.order != null) return 1000
    if (catalogId.startsWith("fv-week-movie")) return 1
    if (catalogId.startsWith("fv-week-series")) return 2
    val services = listOf("netflix", "netflixkids", "max", "disney", "prime", "hulu", "paramount", "appletv", "peacock")
    val i = services.indexOfFirst { catalogId == "fv-$it-movie" || catalogId == "fv-$it-series" }
    if (i < 0) return 1000
    return 10 + i * 2 + if (catalogId.endsWith("-series")) 1 else 0
}

// Forbidden Video: debrid-account rows (Premiumize, TorBox — e.g. Torrentio's "your downloads" catalogs)
// never show on Home.
private val DEBRID_CLOUD_WORDS = listOf("premiumize", "torbox")

private fun HomeCatalogDefinition.isDebridCloudRow(): Boolean =
    listOf(addonName, catalogName, catalogId, defaultTitle).any { field ->
        DEBRID_CLOUD_WORDS.any { field.contains(it, ignoreCase = true) }
    }

private fun HomeCatalogDefinition.isLoadedForActiveProfile(): Boolean {
    val site = com.nuvio.app.core.fvaccount.ForbiddenKids.isSiteCatalog(manifestUrl)
    return if (com.nuvio.app.core.fvaccount.ForbiddenKids.activeAge() != null) {
        site && catalogId.startsWith("fvk-")
    } else {
        // Speed: of the website's lists, only load the ones that are Home rows (the owner's order).
        // Before, all 30+ website lists (up to 300 titles each) loaded just for the previews on top.
        val order = com.nuvio.app.core.fvaccount.ForbiddenRowLayout.order
        if (site && order != null && catalogId !in order) return false
        !catalogId.startsWith("fvk-") && !isDebridCloudRow()
    }
}
private const val HOME_CATALOG_PUBLISH_INTERVAL = 2

private fun prioritizeDefinitions(
    definitions: List<HomeCatalogDefinition>,
    snapshot: HomeCatalogSettingsSnapshot,
): List<HomeCatalogDefinition> {
    val orderedDefinitions = definitions.filter { it.isLoadedForActiveProfile() }.sortedWith(
        compareBy({ it.weekRowRank() }, { snapshot.preferences[it.key]?.order ?: Int.MAX_VALUE })
    )
    val (priority, remainder) = orderedDefinitions.partition { definition ->
        val preference = snapshot.preferences[definition.key]
        if (preference == null) {
            true
        } else {
            preference.enabled || (snapshot.heroEnabled && preference.heroSourceEnabled)
        }
    }
    return priority + remainder
}

/** Forbidden Video: the website's premium streaming-service catalogs, shown as Home rows for grown-ups. */
private val FORBIDDEN_SERVICE_ROW =
    Regex("^fv-(netflix|netflixkids|disney|prime|max|hulu|paramount|appletv|peacock)-(movie|series)$")
