package com.nuvio.app.features.player

import androidx.compose.runtime.Composable

/**
 * Opens the phone's own screen sharing (cast) menu, which mirrors the whole screen to a TV.
 * Null where the platform has no such menu for apps to open.
 */
@Composable
internal expect fun rememberScreenShareLauncher(): (() -> Unit)?
