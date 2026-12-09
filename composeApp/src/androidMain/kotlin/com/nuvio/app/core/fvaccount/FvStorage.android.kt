package com.nuvio.app.core.fvaccount

import android.content.Context
import android.content.SharedPreferences

actual object FvStorage {
    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences("forbidden_account", Context.MODE_PRIVATE)
    }

    actual fun getString(key: String): String? = preferences?.getString(key, null)

    actual fun putString(key: String, value: String?) {
        val editor = preferences?.edit() ?: return
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }
}
