package com.nuvio.app.core.poster

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object CustomPosterUrlRepository {
    private val _pattern = MutableStateFlow(FORBIDDEN_POSTER_PATTERN)
    val pattern: StateFlow<String> = _pattern.asStateFlow()

    private val _enabledScreens = MutableStateFlow(CustomPosterScreen.ALL)
    val enabledScreens: StateFlow<Set<CustomPosterScreen>> = _enabledScreens.asStateFlow()

    private var hasLoaded = false

    fun ensureLoaded() {
        if (hasLoaded) return
        loadFromDisk()
    }

    fun onProfileChanged() {
        loadFromDisk()
    }

    fun clearLocalState() {
        hasLoaded = false
        _pattern.value = FORBIDDEN_POSTER_PATTERN
        _enabledScreens.value = CustomPosterScreen.ALL
    }

    fun setPattern(pattern: String) {
        ensureLoaded()
        val trimmed = pattern.trim().ifBlank { FORBIDDEN_POSTER_PATTERN }
        if (_pattern.value == trimmed) return
        _pattern.value = trimmed
        CustomPosterUrlStorage.savePattern(trimmed.takeIf { it != FORBIDDEN_POSTER_PATTERN })
        com.nuvio.app.features.home.HomeRepository.applyCurrentSettings()
    }

    fun clearPattern() {
        ensureLoaded()
        if (_pattern.value == FORBIDDEN_POSTER_PATTERN) return
        _pattern.value = FORBIDDEN_POSTER_PATTERN
        CustomPosterUrlStorage.savePattern(null)
        com.nuvio.app.features.home.HomeRepository.applyCurrentSettings()
    }

    fun patternForScreen(screen: CustomPosterScreen): String {
        ensureLoaded()
        return if (screen in _enabledScreens.value) _pattern.value else ""
    }

    fun setScreenEnabled(screen: CustomPosterScreen, enabled: Boolean) {
        ensureLoaded()
        val current = _enabledScreens.value
        val updated = if (enabled) current + screen else current - screen
        if (updated == current) return
        _enabledScreens.value = updated
        CustomPosterUrlStorage.saveEnabledScreens(CustomPosterScreen.toKeys(updated))
        com.nuvio.app.features.home.HomeRepository.applyCurrentSettings()
    }

    fun isScreenEnabled(screen: CustomPosterScreen): Boolean {
        ensureLoaded()
        return screen in _enabledScreens.value
    }

    private fun loadFromDisk() {
        hasLoaded = true
        // Forbidden Video: the shared Posters+ style unless this profile set its own pattern.
        _pattern.value = CustomPosterUrlStorage.loadPattern()?.trim()?.ifBlank { null } ?: FORBIDDEN_POSTER_PATTERN
        _enabledScreens.value = CustomPosterScreen.fromKeys(CustomPosterUrlStorage.loadEnabledScreens())
    }
}
