package io.github.kengirie.bouquet.viewer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.kengirie.bouquet.BouquetApplication
import io.github.kengirie.bouquet.MainActivity
import io.github.kengirie.bouquet.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process usable while a site is open in an external browser.
 *
 * Once the browser takes the foreground, Android first blocks our outbound
 * network (so uncached blobs can't be fetched) and later freezes the whole
 * process (so even the loopback listener stops answering). A foreground
 * service prevents both.
 *
 * The service holds no session state: [SessionRegistry] stays the single
 * owner, and the service stops itself as soon as the registry reports that
 * no browser sessions are left.
 */
class BrowserSessionService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val registry get() = (application as BouquetApplication).sessionRegistry
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            registry.browserSessionCount.collect { stopIfUnused() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // Always the first step: the system kills an app whose
        // startForegroundService() isn't followed by startForeground().
        enterForeground()
        if (intent?.action == ACTION_STOP) registry.closeBrowserSessions()
        // The count may have dropped to zero before this command arrived, in
        // which case the collector has nothing new to report.
        stopIfUnused()
        // Sessions die with the process, so there is nothing to restart for.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun stopIfUnused() {
        // lastStartId == 0: created, but the start command is still pending.
        if (lastStartId == 0 || registry.browserSessionCount.value > 0) return
        // Passing the id makes this a no-op if a newer start is on its way.
        stopSelf(lastStartId)
    }

    private fun enterForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification() =
        NotificationCompat.Builder(this, createChannel())
            .setSmallIcon(R.drawable.ic_stat_browser_session)
            .setContentTitle(getString(R.string.browser_session_notification_title))
            .setContentText(getString(R.string.browser_session_notification_text))
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    // Same shape as the launcher icon's intent, so tapping
                    // resumes the existing task instead of stacking a copy.
                    Intent(this, MainActivity::class.java)
                        .setAction(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                0,
                getString(R.string.browser_session_notification_stop),
                PendingIntent.getService(
                    this,
                    0,
                    Intent(this, BrowserSessionService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .setOngoing(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun createChannel(): String {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.browser_session_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        return CHANNEL_ID
    }

    companion object {
        private const val TAG = "BrowserSessionService"
        private const val CHANNEL_ID = "browser_session"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "io.github.kengirie.bouquet.action.STOP_BROWSER_SESSIONS"

        /**
         * Must be called while the app is still in the foreground, i.e.
         * before handing over to the browser: Android 12+ refuses
         * background starts. If it is refused anyway, the browser session
         * still works on a best-effort basis, so don't fail the open.
         */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, BrowserSessionService::class.java),
                )
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Could not start; browser session may stall in the background", e)
            }
        }
    }
}
