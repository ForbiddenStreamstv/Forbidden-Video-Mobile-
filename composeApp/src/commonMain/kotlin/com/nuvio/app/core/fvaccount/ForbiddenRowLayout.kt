package com.nuvio.app.core.fvaccount

import io.ktor.http.HttpMethod
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Forbidden Video: which of the website's rows grown-up profiles see on Home, and in what order.
 * The owner sets this at forbiddentv.com/owner/catalogs; the app reads /catalogs/layout.json when
 * it opens (ForbiddenSync) and keeps the last answer. Null until first loaded (then the built-in
 * rule applies: Top 20 rows and the streaming services).
 */
object ForbiddenRowLayout {
    private const val KEY = "site_rows"

    var order: List<String>? = FvStorage.getString(KEY)?.split(',')?.filter { it.isNotBlank() }
        private set

    suspend fun refresh() {
        runCatching {
            val res = ForbiddenAccount.call(HttpMethod.Get, "/catalogs/layout.json", null, auth = false)
            if (res.status !in 200..299) return
            val ids = res.body["rows"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: return
            val changed = ids != order
            order = ids
            FvStorage.putString(KEY, ids.joinToString(","))
            // Show the new rows/order right away, not only on the next open.
            if (changed) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                com.nuvio.app.features.home.HomeRepository.applyCurrentSettings()
            }
        }
    }

    fun rankOf(catalogId: String): Int? = order?.indexOf(catalogId)?.takeIf { it >= 0 }
}
