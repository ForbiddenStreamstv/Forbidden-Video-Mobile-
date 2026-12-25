package com.nuvio.app.features.player

import androidx.compose.runtime.Composable

// iOS doesn't let apps open Screen Mirroring; it's in Control Center.
@Composable
internal actual fun rememberScreenShareLauncher(): (() -> Unit)? = null
