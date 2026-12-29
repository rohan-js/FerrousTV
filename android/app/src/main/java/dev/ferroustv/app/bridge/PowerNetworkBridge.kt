package dev.ferroustv.app.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Monitors default network connectivity, TV screen on/off state, and
 * Android TV low-power standby mode changes.
 */
class PowerNetworkBridge(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val _isOnline = MutableStateFlow(false)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isScreenOn = MutableStateFlow(powerManager.isInteractive)
    val isScreenOn: StateFlow<Boolean> = _isScreenOn.asStateFlow()

    private val _isLowPowerStandby = MutableStateFlow(readLowPowerStandby())
    val isLowPowerStandby: StateFlow<Boolean> = _isLowPowerStandby.asStateFlow()

    private val registrationLock = Any()

    @Volatile
    private var registered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            updateOnlineState()
        }

        override fun onLost(network: Network) {
            updateOnlineState()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            if (network != connectivityManager.activeNetwork) {
                return
            }
            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val online = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                validated
            _isOnline.value = online
            Log.d(
                TAG,
                "Network capabilities changed: online=$online validated=$validated"
            )
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    _isScreenOn.value = true
                    Log.d(TAG, "Screen ON")
                }

                Intent.ACTION_SCREEN_OFF -> {
                    _isScreenOn.value = false
                    Log.d(TAG, "Screen OFF")
                }

                ACTION_LOW_POWER_STANDBY_CHANGED -> {
                    val standby = readLowPowerStandby()
                    _isLowPowerStandby.value = standby
                    Log.d(TAG, "Low-power standby changed: $standby")
                }
            }
        }
    }

    /** Starts observing network and power state transitions. */
    fun start() {
        synchronized(registrationLock) {
            if (registered) return
            updateOnlineState()
            _isScreenOn.value = powerManager.isInteractive
            _isLowPowerStandby.value = readLowPowerStandby()

            try {
                connectivityManager.registerDefaultNetworkCallback(networkCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register default network callback", e)
            }

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    addAction(ACTION_LOW_POWER_STANDBY_CHANGED)
                }
            }
            ContextCompat.registerReceiver(
                appContext,
                powerReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            registered = true
        }
    }

    /** Stops observing and releases system callbacks. */
    fun stop() {
        synchronized(registrationLock) {
            if (!registered) return
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering network callback", e)
            }
            try {
                appContext.unregisterReceiver(powerReceiver)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering power receiver", e)
            }
            registered = false
        }
    }

    private fun updateOnlineState() {
        val active = connectivityManager.activeNetwork
        val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
        val online = caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        _isOnline.value = online
    }

    private fun readLowPowerStandby(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                powerManager.isLowPowerStandbyEnabled
            } catch (e: Exception) {
                false
            }
        } else {
            false
        }
    }

    companion object {
        private const val TAG = "PowerNetworkBridge"
        private const val ACTION_LOW_POWER_STANDBY_CHANGED =
            "android.os.action.LOW_POWER_STANDBY_ENABLED_CHANGED"
    }
}
