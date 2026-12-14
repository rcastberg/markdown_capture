package org.castberg.markdowncapture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the app in the foreground while captures are being analysed and saved, so the screen
 * going off no longer costs the request its network ("Software caused connection abort").
 *
 * The work itself stays in MainViewModel's coroutines; this service only holds foreground status
 * (exempt from background network restrictions and app standby) and a partial wake lock (the CPU
 * keeps running in Doze), and shows a notification while anything is in flight. MainViewModel
 * drives it from backgroundJobCount through [update].
 */
class ProcessingService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val count = intent?.getIntExtra(EXTRA_COUNT, 1) ?: 1
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, buildNotification(this, count),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        if (wakeLock?.isHeld != true) {
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MarkdownCapture:processing")
                .apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
        }
        // Not sticky: if the process dies the coroutines are gone too; recovery picks the
        // failed captures up on the next start instead.
        return START_NOT_STICKY
    }

    /** Android 15+ caps dataSync services at 6 h a day; never reached in practice, but stop cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "processing"
        private const val NOTIFICATION_ID = 1
        private const val EXTRA_COUNT = "count"
        /** Upper bound on one burst of work, retries and network waits included; released earlier when the service stops. */
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        /**
         * Called on every backgroundJobCount change. 0 → 1 starts the service; that always
         * happens from a user action (shutter, Send, resubmit, or recovery in onStart), i.e. while
         * the app is in the foreground, which Android 12+ requires for starting a foreground
         * service. Later changes only update the notification, and 0 stops the service; both are
         * allowed from the background.
         */
        fun update(context: Context, previous: Int, count: Int) {
            val app = context.applicationContext
            when {
                count <= 0 -> app.stopService(Intent(app, ProcessingService::class.java))
                previous <= 0 -> try {
                    ContextCompat.startForegroundService(
                        app, Intent(app, ProcessingService::class.java).putExtra(EXTRA_COUNT, count)
                    )
                } catch (_: Exception) {
                    // Not allowed right now (app already in the background): the work still runs,
                    // just without protection, and recovery covers a failure.
                }
                else -> runCatching {
                    app.getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, buildNotification(app, count))
                }
            }
        }

        private fun buildNotification(context: Context, count: Int): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Processing captures", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Shown while photos are being analysed and saved"
                        setShowBadge(false)
                    }
                )
            }
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(if (count == 1) "Analysing capture…" else "Analysing $count captures…")
                .setContentText("The note is saved when the model answers")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setContentIntent(open)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }
    }
}
