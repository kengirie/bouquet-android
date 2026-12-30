package io.github.kengirie.bouquet.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import io.github.kengirie.bouquet.BouquetApplication
import io.github.kengirie.bouquet.R
import io.github.kengirie.bouquet.viewer.BrowserSessionService

private const val PREFS_NAME = "browser_launcher"
private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"

/**
 * Returns a function that opens a site, given its address segment, in the
 * system browser.
 *
 * The first call on Android 13+ asks for the notification permission so the
 * [BrowserSessionService] notification (and its Stop action) is visible. The
 * site opens whatever the answer is; the service doesn't need the permission.
 */
@Composable
fun rememberBrowserLauncher(): (addressSegment: String) -> Unit {
    val context = LocalContext.current
    // Saved so the open still completes if the Activity is recreated while
    // the permission dialog is showing.
    var pendingSegment by rememberSaveable { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        pendingSegment?.let { segment ->
            pendingSegment = null
            openInBrowser(context, segment)
        }
    }

    return { segment ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            shouldAskForNotifications(context)
        ) {
            pendingSegment = segment
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openInBrowser(context, segment)
        }
    }
}

/** True at most once per install, and never if already granted. */
private fun shouldAskForNotifications(context: Context): Boolean {
    val granted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS,
    ) == PackageManager.PERMISSION_GRANTED
    if (granted) return false
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return false
    prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
    return true
}

/**
 * Allocates a loopback session and points the system browser at it. No
 * Activity owns the session, so it opts into the registry's idle-timeout
 * sweep, and [BrowserSessionService] keeps the process alive meanwhile.
 */
private fun openInBrowser(context: Context, addressSegment: String) {
    val registry = (context.applicationContext as BouquetApplication).sessionRegistry
    val session = registry.createSession(addressSegment, idleTimeout = true)
    BrowserSessionService.start(context)
    val url = "http://127.0.0.1:${session.port}/"
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        // No browser installed: drop the session, which also stops the service.
        registry.closeSession(session.id)
        Toast.makeText(context, R.string.home_browser_not_found, Toast.LENGTH_LONG).show()
    }
}
