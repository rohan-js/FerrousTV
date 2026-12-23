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
    private const val MAX_PENDING_FRAMES = 64

    /** Must match `ferroustv_core::wire::SCHEMA_HASH` (FNV-1a of `ferroustv-wire-v2:cmd43:evt25`). */
    const val SCHEMA_HASH: Int = 0x1c1c099b.toInt()

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var isInitialized: Boolean = false
        private set

    private val _events = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 1024,
        onBufferOverflow = BufferOverflow.SUSPEND
    )

    private val pendingLock = Any()
    private val pendingFrames = ArrayDeque<ByteArray>()

    /** Binary event frames emitted by the Rust engine. */
    val events: SharedFlow<ByteArray> = _events.asSharedFlow()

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
    @Synchronized
    fun init(dataDir: String, deviceModel: String, lowRam: Boolean): Boolean {
        if (!isLoaded) return false
        if (isInitialized) return true
        isInitialized = nativeInit(SCHEMA_HASH, dataDir, deviceModel, lowRam)
        return isInitialized
    }

    /**
     * Sends a serialized binary command envelope to the Rust engine via a direct [ByteBuffer].
     *
     * @return true if the engine accepted the command.
     */
    fun sendCommand(payload: ByteArray): Boolean {
        if (!isLoaded || !isInitialized) {
            Log.w(TAG, "sendCommand ignored: loaded=$isLoaded initialized=$isInitialized")
            return false
        }
        val direct = ByteBuffer.allocateDirect(payload.size)
        direct.put(payload)
        direct.flip()
        return nativeSendCommand(direct)
    }

    /** Cancels an active media upload immediately, bypassing the command queue. */
    fun cancelUpload() {
        if (!isLoaded || !isInitialized) return
        nativeCancelUpload()
    }

    /** Shuts down the Rust runtime and clears initialization state. */
    @Synchronized
    fun shutdown() {
        if (!isLoaded || !isInitialized) return
        nativeShutdown()
        isInitialized = false
        synchronized(pendingLock) {
            pendingFrames.clear()
        }
    }

    /** Drains any queued binary event batch from the Rust engine, or `null` if none. */
    fun drainEvents(): ByteArray? {
        if (!isLoaded || !isInitialized) return null
        return nativeDrainEvents()
    }

    /** Returns and clears any event frames buffered before the first collector attached. */
    fun drainPendingEvents(): List<ByteArray> = synchronized(pendingLock) {
        if (pendingFrames.isEmpty()) return emptyList()
        val copy = pendingFrames.toList()
        pendingFrames.clear()
        copy
    }

    /**
     * Callback invoked by the Rust engine with a byte array
     * containing a batched event frame.
     */
    @Keep
    fun onNativeEvents(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val buffered = synchronized(pendingLock) {
            if (_events.subscriptionCount.value == 0) {
                enqueuePendingLocked(bytes)
                true
            } else {
                false
            }
        }
        if (buffered) return
        // SUSPEND overflow: tryEmit returns false when the buffer is full. Fall back to
        // the pending queue instead of dropping the frame; the collector drains it.
        if (!_events.tryEmit(bytes)) {
            synchronized(pendingLock) { enqueuePendingLocked(bytes) }
        }
    }

    private fun enqueuePendingLocked(bytes: ByteArray) {
        if (pendingFrames.size >= MAX_PENDING_FRAMES) {
            pendingFrames.removeFirst()
        }
        pendingFrames.addLast(bytes)
    }

    private external fun nativeInit(
        schemaHash: Int,
        dataDir: String,
        deviceModel: String,
        lowRam: Boolean
    ): Boolean

    private external fun nativeSendCommand(buffer: ByteBuffer): Boolean
    private external fun nativeCancelUpload()
    private external fun nativeShutdown()
    private external fun nativeDrainEvents(): ByteArray?
}
