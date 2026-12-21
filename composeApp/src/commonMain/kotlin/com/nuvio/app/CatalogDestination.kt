package com.nuvio.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.nuvio.app.features.catalog.CatalogScreen
import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.library.toLibraryItem
import com.nuvio.app.features.servers.ServerCatalog
import com.nuvio.app.navigation.CatalogRoute
import com.nuvio.app.navigation.DetailRoute
import com.nuvio.app.navigation.NuvioNavigator

internal data class CatalogLaunch(
    val title: String,
    val subtitle: String,
    val target: CatalogTarget,
    /** Forbidden Video: set for a Popular Networks page (e.g. "netflix"): a Movies / TV Shows drop-down shows under the title. */
    val networkKey: String? = null,
)

internal object CatalogLaunchStore {
    private var nextLaunchId = 1L
    private val launches = mutableMapOf<Long, CatalogLaunch>()

    fun put(launch: CatalogLaunch): Long {
        val launchId = nextLaunchId++
        launches[launchId] = launch
        return launchId
    }

    fun get(launchId: Long): CatalogLaunch? = launches[launchId]

    fun remove(launchId: Long) {
        launches.remove(launchId)
    }
}

internal fun NuvioNavigator.openPreview(meta: MetaPreview) {
    // Forbidden Video: a Popular Networks tile opens that network's page (its movies and shows).
    if (meta.id.startsWith("fvnet:")) {
        // "fvnet:netflix:series" → the website's fv-netflix-series list; "fvnet:netflix" → both mixed.
        val parts = meta.id.removePrefix("fvnet:").split(':')
        val typed = parts.size == 2 && parts[1] in setOf("movie", "series")
        val target = com.nuvio.app.features.catalog.CatalogTarget.Addon(
            manifestUrl = com.nuvio.app.core.fvaccount.ForbiddenAccount.builtInCatalogsUrl,
            contentType = if (typed) parts[1] else "movie",
            catalogId = if (typed) "fv-${parts[0]}-${parts[1]}" else "fvnet-${parts[0]}",
            supportsPagination = true,
        )
        val launchId = CatalogLaunchStore.put(
            CatalogLaunch(title = meta.name, subtitle = "", target = target, networkKey = parts[0].takeIf { typed }),
        )
        navigate(CatalogRoute(launchId = launchId, title = meta.name, subtitle = null))
        return
    }
    val collection = ServerCatalog.collectionTarget(meta)
    if (collection == null) {
        navigate(DetailRoute(type = meta.type, id = meta.id, title = meta.name))
        return
    }
    val subtitle = ServerCatalog.sourceLabel(collection)
    val launchId = CatalogLaunchStore.put(CatalogLaunch(title = meta.name, subtitle = subtitle, target = collection))
    navigate(CatalogRoute(launchId = launchId, title = meta.name, subtitle = subtitle))
}

@Composable
internal fun CatalogDestination(
    route: CatalogRoute,
    navController: NuvioNavigator,
    onPosterLongClick: (PosterActionTarget) -> Unit,
) {
    val onBack = rememberGuardedPopBackStack(navController, route)
    val launch = remember(route.launchId) { CatalogLaunchStore.get(route.launchId) }
    if (launch == null) {
        LaunchedEffect(route.launchId) { onBack() }
        return
    }

    // Forbidden Video: a network page switches between its Movies and TV Shows lists.
    val networkKey = launch.networkKey
    var networkType by androidx.compose.runtime.saveable.rememberSaveable(route.launchId) {
        androidx.compose.runtime.mutableStateOf((launch.target as? CatalogTarget.Addon)?.contentType ?: "movie")
    }
    val target = if (networkKey != null) {
        CatalogTarget.Addon(
            manifestUrl = com.nuvio.app.core.fvaccount.ForbiddenAccount.builtInCatalogsUrl,
            contentType = networkType,
            catalogId = "fv-$networkKey-$networkType",
            supportsPagination = true,
        )
    } else {
        launch.target
    }
    androidx.compose.runtime.key(target) { CatalogScreen(
        title = if (networkKey != null) launch.title.removeSuffix(" Movies").removeSuffix(" TV Shows") else launch.title,
        subtitle = launch.subtitle,
        target = target,
        headerExtra = if (networkKey != null) {
            { com.nuvio.app.features.catalog.NetworkTypeDropdown(selected = networkType, onSelect = { networkType = it }) }
        } else {
            null
        },
        onBack = onBack,
        onPosterClick = navController::openPreview,
        onPosterLongClick = { meta: MetaPreview ->
            onPosterLongClick(
                if (target is CatalogTarget.Library) {
                    PosterActionTarget(
                        preview = meta,
                        libraryItem = meta.toLibraryItem(savedAtEpochMs = 0L),
                        libraryListKey = target.sectionType,
                    )
                } else {
                    PosterActionTarget(preview = meta)
                },
            )
        },
        modifier = Modifier.fillMaxSize(),
    ) }
}
