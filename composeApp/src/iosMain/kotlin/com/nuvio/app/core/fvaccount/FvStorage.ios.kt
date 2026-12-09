package com.nuvio.app.core.fvaccount

import platform.Foundation.NSUserDefaults

actual object FvStorage {
    private fun k(key: String) = "fv_$key"

    actual fun getString(key: String): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(k(key))

    actual fun putString(key: String, value: String?) {
        if (value == null) NSUserDefaults.standardUserDefaults.removeObjectForKey(k(key))
        else NSUserDefaults.standardUserDefaults.setObject(value, forKey = k(key))
    }
}
