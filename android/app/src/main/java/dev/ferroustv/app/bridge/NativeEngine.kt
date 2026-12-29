package dev.ferroustv.app.bridge

import android.util.Log
import androidx.annotation.Keep
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.nio.ByteBuffer

/**
 * Minimal JNI bridge to the Rust `ferroustv_core` shared library.
 *
 * Uses a single binary command entry point and a single batched ByteBuffer
 * callback from Rust to keep the JNI surface tiny and R8-friendly.
 */
@Keep
object NativeEngine {

    private const val TAG = "NativeEngine"
    private const val LIB_NAME = "ferroustv_core"
    private const val MAX_PENDING_FRAMES = 256

    /** Must match `ferroustv_core::wire::SCHEMA_HASH` (FNV-1a of `ferroustv-wire-v3:cmd59:evt32`). */
    const val SCHEMA_HASH: Int = -0x6cb732bd // 0x9348cd43

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var isInitialized: Boolean = false
        private set

    private val lifecycleLock = Any()
    private val eventQueueLock = Any()
    private val eventQueue = ArrayDeque<ByteArray>()

    private val _eventWakeup = MutableSharedFlow<Unit>(
        replay = 1,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /**
     * Coalescing wakeup signal emitted whenever one or more frames are queued.
     * Consumers collect this flow and call [drainPendingEvents] to read frames
     * in strict FIFO order.
     */
    val eventWakeup: SharedFlow<Unit> = _eventWakeup.asSharedFlow()

    init {
        isLoaded = try {
            System.loadLibrary(LIB_NAME)
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load native library lib$LIB_NAME.so", e)
            false
        }
    }

    /**
     * Initializes the Rust runtime with the app's private data directory,
     * device model string (shown in WhatsApp Linked Devices), and low-RAM hint.
     */
    fun init(dataDir: String, deviceModel: String, lowRam: Boolean): Boolean =
        synchronized(lifecycleLock) {
            if (!isLoaded) return false
            if (isInitialized) return true
            isInitialized = nativeInit(SCHEMA_HASH, dataDir, deviceModel, lowRam)
            return isInitialized
        }

    /**
     * Sends a serialized binary command envelope to the Rust engine via a direct [ByteBuffer].
     *
     * When [sensitive] is `true`, the direct buffer is zeroized immediately in `finally`
     * after the native call returns.
     *
     * @return true if the engine accepted the command.
     */
    fun sendCommand(payload: ByteArray, sensitive: Boolean = false): Boolean =
        synchronized(lifecycleLock) {
            if (!isLoaded || !isInitialized) {
                Log.w(TAG, "sendCommand ignored: loaded=$isLoaded initialized=$isInitialized")
                return false
            }
            val direct = ByteBuffer.allocateDirect(payload.size)
            try {
                direct.put(payload)
                direct.flip()
                return nativeSendCommand(direct, payload.size)
            } finally {
                if (sensitive) {
                    direct.clear()
                    for (i in payload.indices) {
                        direct.put(i, 0.toByte())
                    }
                }
            }
        }

    /** Cancels an active media upload immediately, bypassing the command queue. */
    fun cancelUpload() {
        synchronized(lifecycleLock) {
            if (!isLoaded || !isInitialized) return
            nativeCancelUpload()
        }
    }

    /** Shuts down the Rust runtime and clears initialization state. */
    fun shutdown() {
        synchronized(lifecycleLock) {
            if (!isLoaded || !isInitialized) return
            nativeShutdown()
            isInitialized = false
        }
        synchronized(eventQueueLock) {
            eventQueue.clear()
        }
    }

    /** Drains any queued binary event batch from the Rust engine, or `null` if none. */
    fun drainEvents(): ByteArray? = synchronized(lifecycleLock) {
        if (!isLoaded || !isInitialized) return null
        return nativeDrainEvents()
    }

    /** Returns and clears all queued event frames in strict FIFO order. */
    fun drainPendingEvents(): List<ByteArray> = synchronized(eventQueueLock) {
        if (eventQueue.isEmpty()) return emptyList()
        val copy = ArrayList<ByteArray>(eventQueue.size)
        copy.addAll(eventQueue)
        eventQueue.clear()
        copy
    }

    /**
     * Callback invoked by the Rust engine with a byte array
     * containing a batched event frame.
     */
    @Keep
    fun onNativeEvents(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(eventQueueLock) {
            enqueueLocked(bytes)
        }
        _eventWakeup.tryEmit(Unit)
    }

    private fun enqueueLocked(bytes: ByteArray) {
        if (eventQueue.size >= MAX_PENDING_FRAMES) {
            val evictIndex = eventQueue.indexOfFirst { !isCriticalEventFrame(it) }
            if (evictIndex >= 0) {
                eventQueue.removeAt(evictIndex)
                Log.w(TAG, "Event queue full ($MAX_PENDING_FRAMES); evicted oldest non-critical frame")
            } else {
                Log.w(TAG, "Event queue saturated with critical frames ($MAX_PENDING_FRAMES); keeping newest")
            }
        }
        eventQueue.addLast(bytes)
    }

    private fun isCriticalEventFrame(bytes: ByteArray): Boolean {
        val events = WireCodec.decodeEvents(bytes)
        return events.any { it is WireCodec.WireEvent.Ready || it is WireCodec.WireEvent.AppLockState }
    }

    private external fun nativeInit(
        schemaHash: Int,
        dataDir: String,
        deviceModel: String,
        lowRam: Boolean
    ): Boolean

    private external fun nativeSendCommand(buffer: ByteBuffer, len: Int): Boolean
    private external fun nativeCancelUpload()
    private external fun nativeShutdown()
    private external fun nativeDrainEvents(): ByteArray?
}
