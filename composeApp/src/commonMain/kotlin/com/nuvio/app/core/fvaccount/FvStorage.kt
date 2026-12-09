package com.nuvio.app.core.fvaccount

/** Forbidden Video: small key/value store for the account (token, username, backup sync state). */
internal expect object FvStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}
