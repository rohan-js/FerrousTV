package dev.ferroustv.app.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import dev.ferroustv.app.FerrousTvApp
import dev.ferroustv.app.R
import dev.ferroustv.app.bridge.NativeEngine
import dev.ferroustv.app.bridge.WireCodec
import dev.ferroustv.app.ui.CallActivity

/**
 * Active VoIP call foreground service (`phoneCall|microphone|camera`).
 * Uses [NotificationCompat.CallStyle] and verifies runtime microphone/camera permissions
 * before promoting the foreground service type on Android 14+.
 */
class FerrousTvCallService : Service() {

    private var hangupReceiverRegistered = false
    private var activeCallId: String? = null

    private val hangupReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CallActivity.ACTION_PIP_HANGUP) {
                handleHangup(intent)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(CallActivity.ACTION_PIP_HANGUP)
        ContextCompat.registerReceiver(this, hangupReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        hangupReceiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CallActivity.ACTION_PIP_HANGUP) {
            handleHangup(intent)
            return START_NOT_STICKY
        }

        val incomingCallId = intent?.getStringExtra(CallActivity.EXTRA_CALL_ID)
        if (!incomingCallId.isNullOrEmpty()) {
            activeCallId = incomingCallId
        }
        val callerName = intent?.getStringExtra(CallActivity.EXTRA_CALLER_NAME) ?: "WhatsApp Call"
        val wantsVideo = intent?.getBooleanExtra(EXTRA_VIDEO_CALL, false) ?: false

        val callIntent = Intent(this, CallActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            if (!activeCallId.isNullOrEmpty()) {
                putExtra(CallActivity.EXTRA_CALL_ID, activeCallId)
            }
            putExtra(CallActivity.EXTRA_CALLER_NAME, callerName)
        }
        val contentPending = PendingIntent.getActivity(
            this,
            5101,
            callIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val hangupPending = PendingIntent.getBroadcast(
            this,
            5102,
            Intent(CallActivity.ACTION_PIP_HANGUP).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val caller = Person.Builder()
            .setName(callerName)
            .setImportant(true)
            .build()

        val notification: Notification = NotificationCompat.Builder(this, FerrousTvApp.CHANNEL_CALLS)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(callerName)
            .setContentText(if (wantsVideo) "Ongoing video call" else "Ongoing audio call")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(contentPending)
            .setStyle(NotificationCompat.CallStyle.forOngoingCall(caller, hangupPending))
            .build()

        val started = startCallForeground(notification, wantsVideo)
        if (!started) {
            activeCallId = null
            stopSelf()
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    private fun startCallForeground(notification: Notification, wantsVideo: Boolean): Boolean {
        val hasMic = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasCam = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

        var mediaType = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasMic) {
                mediaType = mediaType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (wantsVideo && hasCam) {
                mediaType = mediaType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or mediaType
                startForeground(NOTIFICATION_ID, notification, serviceType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && mediaType != 0) {
                Log.w(TAG, "phoneCall FGS type denied on API 34+, falling back to media FGS type=$mediaType", e)
                return try {
                    startForeground(NOTIFICATION_ID, notification, mediaType)
                    true
                } catch (fallbackError: SecurityException) {
                    Log.e(TAG, "Fallback call foreground service promotion failed", fallbackError)
                    false
                }
            }
            Log.e(TAG, "Unable to promote call service to foreground due to security restriction", e)
            false
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.e(TAG, "Call foreground service start not allowed in current app state", e)
                false
            } else {
                throw e
            }
        }
    }

    override fun onDestroy() {
        activeCallId = null
        if (hangupReceiverRegistered) {
            runCatching { unregisterReceiver(hangupReceiver) }
            hangupReceiverRegistered = false
        }
        super.onDestroy()
    }

    private fun handleHangup(intent: Intent?) {
        val callId = intent?.getStringExtra(CallActivity.EXTRA_CALL_ID)?.takeIf { it.isNotEmpty() }
            ?: activeCallId
        activeCallId = null
        if (!callId.isNullOrEmpty() && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeHangupCall(callId))
        }
        (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
        stopCallForeground()
    }

    private fun stopCallForeground() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "FerrousTvCallService"
        const val CHANNEL_ID = FerrousTvApp.CHANNEL_CALLS
        const val NOTIFICATION_ID = 4201
        const val EXTRA_VIDEO_CALL = "extra_video_call"
    }
}
