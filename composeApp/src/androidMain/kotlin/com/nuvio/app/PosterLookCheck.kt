package com.nuvio.app

import android.content.Context
import coil3.SingletonImageLoader
import java.net.HttpURLConnection
import java.net.URL

/**
 * When the app opens, asks forbiddentv.com which poster look is current (it changes each time the owner
 * presses Save in the poster designer). If it changed since last time, the saved posters are cleared so
 * every screen loads the new look.
 */
object PosterLookCheck {
    private const val VERSION_URL = "https://forbiddentv.com/fvposter-version"

    fun start(context: Context) {
        val app = context.applicationContext
        Thread {
            try {
                val conn = URL(VERSION_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.useCaches = false
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val v = Regex("\"v\"\\s*:\\s*(\\d+)").find(body)?.groupValues?.get(1) ?: return@Thread
                val prefs = app.getSharedPreferences("fv_poster_look", Context.MODE_PRIVATE)
                val old = prefs.getString("v", null)
                if (old != null && old != v) {
                    val loader = SingletonImageLoader.get(app)
                    loader.memoryCache?.clear()
                    loader.diskCache?.clear()
                }
                prefs.edit().putString("v", v).apply()
            } catch (_: Throwable) {
            }
        }.apply {
            isDaemon = true
            name = "fv-poster-look"
        }.start()
    }
}
