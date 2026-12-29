package dev.ferroustv.app.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.ferroustv.app.FerrousTvApp
import dev.ferroustv.app.R
import dev.ferroustv.app.ui.TvMainActivity

/**
 * Opt-in `remoteMessaging` foreground service (disabled by default in Settings).
 * Posts a quiet ongoing notification and routes deep-link notification taps back to
 * [TvMainActivity] carrying `(accountSlot, chatId, msgId)`. Message previews are hidden by default.
 */
class FerrousTvSyncService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val accountSlot = intent.getIntExtra(EXTRA_ACCOUNT_SLOT, 0)
        val chatId = intent.getStringExtra(EXTRA_CHAT_ID)
        val msgId = intent.getStringExtra(EXTRA_MSG_ID)
        val hidePreview = intent.getBooleanExtra(EXTRA_HIDE_PREVIEW, true)
        val previewText = intent.getStringExtra(EXTRA_PREVIEW_TEXT)

        val contentText = if (hidePreview || previewText.isNullOrBlank()) {
            "Background sync active • Message previews hidden"
        } else {
            previewText
        }

        val notification = buildNotification(contentText, accountSlot, chatId, msgId)
        val started = startSyncForeground(notification)
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    private fun startSyncForeground(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            Log.e(TAG, "Unable to promote sync service to foreground due to security restriction", e)
            false
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.e(TAG, "Sync foreground service start not allowed in current app state", e)
                false
            } else {
                throw e
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(
        contentText: String,
        accountSlot: Int,
        chatId: String?,
        msgId: String?
    ): Notification {
        val deepLinkIntent = Intent(this, TvMainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_ACCOUNT_SLOT, accountSlot)
            if (!chatId.isNullOrBlank()) putExtra(EXTRA_CHAT_ID, chatId)
            if (!msgId.isNullOrBlank()) putExtra(EXTRA_MSG_ID, msgId)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            DEEP_LINK_REQUEST_CODE,
            deepLinkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, FerrousTvApp.CHANNEL_SYNC)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val TAG = "FerrousTvSyncService"
        const val CHANNEL_ID = FerrousTvApp.CHANNEL_SYNC
        const val NOTIFICATION_ID = 4101
        private const val DEEP_LINK_REQUEST_CODE = 4102

        const val EXTRA_ACCOUNT_SLOT = "accountSlot"
        const val EXTRA_CHAT_ID = "chatId"
        const val EXTRA_MSG_ID = "msgId"
        const val EXTRA_HIDE_PREVIEW = "hidePreview"
        const val EXTRA_PREVIEW_TEXT = "previewText"
    }
}
