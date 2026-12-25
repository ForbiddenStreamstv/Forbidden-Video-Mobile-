package com.nuvio.app.features.player

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private const val GOOGLE_HOME_PACKAGE = "com.google.android.apps.chromecast.app"
private const val SMART_VIEW_PACKAGE = "com.samsung.android.smartmirroring"

private data class ScreenShareLabels(
    val chooseTv: String,
    val google: String,
    val samsung: String,
    val unavailable: String,
)

@Composable
internal actual fun rememberScreenShareLauncher(): (() -> Unit)? {
    val activity = LocalContext.current.findScreenShareActivity() ?: return null
    val labels = ScreenShareLabels(
        chooseTv = stringResource(Res.string.screen_share_choose_tv),
        google = stringResource(Res.string.screen_share_google),
        samsung = stringResource(Res.string.screen_share_samsung),
        unavailable = stringResource(Res.string.screen_share_unavailable),
    )
    return remember(activity, labels) { { activity.openScreenShare(labels) } }
}

private fun Activity.openScreenShare(labels: ScreenShareLabels) {
    // Samsung's Smart View often can't see Google TVs and Chromecasts, so ask which TV it is.
    if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(labels.chooseTv)
            .setItems(arrayOf(labels.google, labels.samsung)) { _, which ->
                val opened = if (which == 0) openGoogleHome() else openSmartView()
                if (!opened) showUnavailable(labels)
            }
            .show()
        return
    }
    if (!openCastSettings() && !openGoogleHome()) showUnavailable(labels)
}

private fun Activity.openCastSettings(): Boolean = tryStart(Intent(Settings.ACTION_CAST_SETTINGS))

private fun Activity.openSmartView(): Boolean =
    tryStart(Intent("com.samsung.wfd.LAUNCH_WFD_PICKER_DLG")) ||
        tryStart(Intent().setClassName(SMART_VIEW_PACKAGE, "$SMART_VIEW_PACKAGE.CastingActivity")) ||
        openCastSettings()

/** Opens Google Home, or its Play Store page when it isn't installed. */
private fun Activity.openGoogleHome(): Boolean {
    val home = packageManager.getLaunchIntentForPackage(GOOGLE_HOME_PACKAGE)
    if (home != null && tryStart(home)) return true
    return tryStart(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$GOOGLE_HOME_PACKAGE")))
}

private fun Activity.tryStart(intent: Intent): Boolean = runCatching {
    // Not treated as leaving the app, so the player doesn't shrink into picture-in-picture.
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
}.isSuccess

private fun Activity.showUnavailable(labels: ScreenShareLabels) {
    Toast.makeText(this, labels.unavailable, Toast.LENGTH_LONG).show()
}

private tailrec fun Context.findScreenShareActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findScreenShareActivity()
        else -> null
    }
