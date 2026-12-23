package dev.ferroustv.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.net.ConnectivityManager
import android.util.Log
import dev.ferroustv.app.bridge.AudioFocusBridge
import dev.ferroustv.app.bridge.Camera2Bridge
import dev.ferroustv.app.bridge.KeystoreBridge
import dev.ferroustv.app.bridge.MemoryLifecycleWatcher
import dev.ferroustv.app.bridge.NativeEngine
import dev.ferroustv.app.bridge.PowerNetworkBridge
import dev.ferroustv.app.bridge.WireCodec
import dev.ferroustv.app.ui.MediaViewerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Application entry point for FerrousTV.
 *
 * Bootstraps notification channels, hardware-backed database key unwrapping,
 * the Rust native engine, and lightweight system lifecycle/hardware bridges.
 */
class FerrousTvApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var keystoreBridge: KeystoreBridge
        private set
    lateinit var powerNetworkBridge: PowerNetworkBridge
        private set
    lateinit var audioFocusBridge: AudioFocusBridge
        private set
    lateinit var memoryLifecycleWatcher: MemoryLifecycleWatcher
        private set
    lateinit var camera2Bridge: Camera2Bridge
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        createNotificationChannels()

        keystoreBridge = KeystoreBridge(this)
        powerNetworkBridge = PowerNetworkBridge(this)
        audioFocusBridge = AudioFocusBridge(this)
        camera2Bridge = Camera2Bridge(this)

        memoryLifecycleWatcher = MemoryLifecycleWatcher(
            onAppBackgrounded = {
                Log.d(TAG, "App entered background")
            },
            onAppForegrounded = {
                Log.d(TAG, "App returned to foreground")
            },
            onMemoryTrim = { level ->
                Log.d(TAG, "Memory trim requested: level=$level")
                if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
                    MediaViewerActivity.releaseSingletonPlayer()
                }
                if (NativeEngine.isInitialized) {
                    NativeEngine.sendCommand(WireCodec.encodeTrimMemory(level))
                }
            }
        )
        memoryLifecycleWatcher.start(this)

        initializeNativeEngine()
        powerNetworkBridge.start()
        observePowerAndNetwork()
    }

    private fun observePowerAndNetwork() {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)

        appScope.launch {
            powerNetworkBridge.isOnline
                .drop(1)
                .collect { online ->
                    val metered = connectivityManager?.isActiveNetworkMetered ?: false
                    if (NativeEngine.isInitialized) {
                        NativeEngine.sendCommand(WireCodec.encodeNetworkChanged(online, metered))
                    }
                }
        }

        appScope.launch {
            combine(
                powerNetworkBridge.isScreenOn,
                powerNetworkBridge.isLowPowerStandby
            ) { screenOn, standby ->
                !screenOn || standby
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { inStandby ->
                    if (NativeEngine.isInitialized) {
                        val cmd = if (inStandby) {
                            WireCodec.encodeEnterStandby()
                        } else {
                            WireCodec.encodeForceReconnect()
                        }
                        NativeEngine.sendCommand(cmd)
                    }
                }
        }
    }

    private fun initializeNativeEngine() {
        val dbKey = try {
            keystoreBridge.loadOrCreateDatabaseKey()
        } catch (e: SecurityException) {
            Log.e(TAG, "KeystoreBridge failed closed; refusing to start engine", e)
            return
        }

        try {
            val activityManager = getSystemService(android.app.ActivityManager::class.java)
            val isLowRam = activityManager?.isLowRamDevice ?: true
            val model = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android TV"
            val loaded = NativeEngine.init(filesDir.absolutePath, model, isLowRam)
            Log.i(TAG, "NativeEngine init result: loaded=$loaded lowRam=$isLowRam")
            if (loaded) {
                val unlockFrame = WireCodec.encodeUnlockAccount(0, dbKey)
                try {
                    NativeEngine.sendCommand(unlockFrame)
                } finally {
                    unlockFrame.fill(0)
                }
            }
        } finally {
            dbKey.fill(0)
        }
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val messages = NotificationChannel(
            CHANNEL_MESSAGES,
            getString(R.string.notif_channel_messages),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notif_channel_messages_desc)
        }

        val calls = NotificationChannel(
            CHANNEL_CALLS,
            getString(R.string.notif_channel_calls),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.notif_channel_calls_desc)
        }

        val sync = NotificationChannel(
            CHANNEL_SYNC,
            getString(R.string.notif_channel_sync),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_sync_desc)
            setShowBadge(false)
        }

        manager.createNotificationChannels(listOf(messages, calls, sync))
    }

    companion object {
        private const val TAG = "FerrousTvApp"

        const val CHANNEL_MESSAGES = "ferroustv_messages"
        const val CHANNEL_CALLS = "ferroustv_calls"
        const val CHANNEL_SYNC = "ferroustv_sync"

        @Volatile
        lateinit var instance: FerrousTvApp
            private set
    }
}
