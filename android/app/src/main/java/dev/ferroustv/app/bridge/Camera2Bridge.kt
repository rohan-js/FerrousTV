package dev.ferroustv.app.bridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Discovers external USB webcams (`LENS_FACING_EXTERNAL`) on Android TV
 * devices, tracks hotplug events via [CameraManager.AvailabilityCallback],
 * and manages a Camera2 `TEMPLATE_PREVIEW` capture session onto a [Surface].
 *
 * When no external camera is present or `CAMERA` permission is missing,
 * callers gracefully fall back to audio-only calling.
 */
class Camera2Bridge(context: Context) {

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _externalCameraId = MutableStateFlow<String?>(null)

    /** Currently available USB webcam ID, or null for audio-only fallback. */
    val externalCameraId: StateFlow<String?> = _externalCameraId.asStateFlow()

    val hasExternalCamera: Boolean
        get() = _externalCameraId.value != null

    @Volatile
    private var registered = false
    private val registrationLock = Any()

    private val cameraLock = Any()
    private var previewGeneration = 0L
    private var activeCameraId: String? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null

    private data class PreviewResources(
        val session: CameraCaptureSession?,
        val device: CameraDevice?,
        val thread: HandlerThread?,
        val handler: Handler?
    )

    private val availabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (isExternalCamera(cameraId)) {
                Log.i(TAG, "USB webcam connected: id=$cameraId")
                _externalCameraId.value = cameraId
            }
        }

        override fun onCameraUnavailable(cameraId: String) {
            val isSelfOpen = synchronized(cameraLock) { activeCameraId == cameraId }
            if (isSelfOpen) {
                return
            }
            if (_externalCameraId.value == cameraId) {
                Log.i(TAG, "USB webcam disconnected: id=$cameraId")
                _externalCameraId.value = findExternalCameraId()
            }
        }
    }

    /** Starts hotplug discovery and performs an initial camera scan off the main thread. */
    fun start() {
        synchronized(registrationLock) {
            if (registered) return
            val bgHandler = synchronized(cameraLock) { ensureCameraHandlerLocked() }
            cameraManager.registerAvailabilityCallback(availabilityCallback, bgHandler)
            bgHandler.post {
                _externalCameraId.value = findExternalCameraId()
            }
            registered = true
        }
    }

    /** Stops any active preview session and unregisters hotplug discovery. */
    fun stop() {
        val resources = synchronized(cameraLock) {
            val detached = detachPreviewLocked()
            val thread = cameraThread
            val handler = cameraHandler
            cameraThread = null
            cameraHandler = null
            detached.copy(thread = thread, handler = handler)
        }
        scheduleTeardown(resources, quitThread = true)
        synchronized(registrationLock) {
            if (!registered) return
            runCatching { cameraManager.unregisterAvailabilityCallback(availabilityCallback) }
            registered = false
        }
    }

    /**
     * Opens the first detected `LENS_FACING_EXTERNAL` USB webcam on a dedicated
     * [HandlerThread] (`FerrousCamera2`) and starts a `TEMPLATE_PREVIEW` capture
     * session rendering onto [surface].
     *
     * Fast validation runs synchronously on the caller thread; camera open and
     * session teardown run asynchronously on `FerrousCamera2` without holding
     * [cameraLock] across Binder HAL calls.
     *
     * Returns `false` gracefully when no external camera is available, the
     * `CAMERA` permission has not been granted, or [surface] is invalid.
     */
    @SuppressLint("MissingPermission")
    fun startPreview(
        surface: Surface,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        if (!surface.isValid) {
            val msg = "Cannot start preview: target Surface is invalid"
            Log.w(TAG, msg)
            onError?.invoke(msg)
            return false
        }

        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "CAMERA permission not granted; falling back to audio-only"
            Log.w(TAG, msg)
            onError?.invoke(msg)
            return false
        }

        val cameraId = _externalCameraId.value ?: findExternalCameraId()?.also {
            _externalCameraId.value = it
        } ?: run {
            val msg = "No external USB webcam found; falling back to audio-only"
            Log.i(TAG, msg)
            onError?.invoke(msg)
            return false
        }

        val (previous, handler, gen) = synchronized(cameraLock) {
            val prev = detachPreviewLocked()
            val bgHandler = ensureCameraHandlerLocked()
            activeCameraId = cameraId
            previewSurface = surface
            Triple(prev, bgHandler, previewGeneration)
        }

        val posted = handler.post {
            closeResources(previous.session, previous.device)

            val stillValid = synchronized(cameraLock) {
                previewGeneration == gen &&
                    activeCameraId == cameraId &&
                    previewSurface === surface
            }
            if (!stillValid) return@post

            if (!runCatching { surface.isValid }.getOrDefault(false)) {
                stopPreviewIfGeneration(gen)
                notifyError(onError, "Cannot start preview: target Surface is no longer valid")
                return@post
            }

            try {
                cameraManager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            val targetSurface = synchronized(cameraLock) {
                                val valid = previewGeneration == gen &&
                                    previewSurface === surface &&
                                    cameraHandler != null &&
                                    runCatching { surface.isValid }.getOrDefault(false)
                                if (!valid) {
                                    null
                                } else {
                                    cameraDevice = camera
                                    previewSurface
                                }
                            }
                            if (targetSurface == null) {
                                runCatching { camera.close() }
                                return
                            }

                            createPreviewSession(camera, targetSurface, handler, gen, onError)
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            Log.i(TAG, "USB webcam disconnected during preview: id=${camera.id}")
                            runCatching { camera.close() }
                            val wasCurrent = synchronized(cameraLock) {
                                if (previewGeneration == gen) {
                                    if (cameraDevice === camera) cameraDevice = null
                                    captureSession = null
                                    activeCameraId = null
                                    previewSurface = null
                                    previewGeneration++
                                    true
                                } else {
                                    false
                                }
                            }
                            if (wasCurrent) {
                                notifyError(onError, "USB webcam disconnected")
                            }
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            val msg = "USB webcam error=$error on id=${camera.id}; falling back to audio-only"
                            Log.w(TAG, msg)
                            runCatching { camera.close() }
                            val wasCurrent = synchronized(cameraLock) {
                                if (previewGeneration == gen) {
                                    if (cameraDevice === camera) cameraDevice = null
                                    captureSession = null
                                    activeCameraId = null
                                    previewSurface = null
                                    previewGeneration++
                                    true
                                } else {
                                    false
                                }
                            }
                            if (wasCurrent) {
                                notifyError(onError, msg)
                            }
                        }
                    },
                    handler
                )
            } catch (e: SecurityException) {
                val msg = "CAMERA permission denied while opening $cameraId"
                Log.w(TAG, msg, e)
                stopPreviewIfGeneration(gen)
                notifyError(onError, msg)
            } catch (e: Exception) {
                val msg = "Failed to open USB webcam $cameraId; falling back to audio-only"
                Log.w(TAG, msg, e)
                stopPreviewIfGeneration(gen)
                notifyError(onError, msg)
            }
        }
        if (!posted) {
            scheduleTeardown(previous, quitThread = false)
            stopPreviewIfGeneration(gen)
            val msg = "Failed to schedule camera open on background thread"
            Log.w(TAG, msg)
            onError?.invoke(msg)
            return false
        }
        return true
    }

    /** Cleanly closes the capture session and camera device off the caller thread. */
    fun stopPreview() {
        val resources = synchronized(cameraLock) {
            detachPreviewLocked()
        }
        scheduleTeardown(resources, quitThread = false)
    }

    private fun stopPreviewIfGeneration(gen: Long) {
        val resources = synchronized(cameraLock) {
            if (previewGeneration != gen) return
            detachPreviewLocked()
        }
        scheduleTeardown(resources, quitThread = false)
    }

    private fun createPreviewSession(
        camera: CameraDevice,
        surface: Surface,
        handler: Handler,
        gen: Long,
        onError: ((String) -> Unit)?
    ) {
        if (!runCatching { surface.isValid }.getOrDefault(false)) {
            val msg = "Cannot create capture session: target Surface is no longer valid"
            Log.w(TAG, msg)
            stopPreviewIfGeneration(gen)
            notifyError(onError, msg)
            return
        }

        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val surfaceValid = runCatching { surface.isValid }.getOrDefault(false)
                val accepted = synchronized(cameraLock) {
                    if (previewGeneration != gen || cameraDevice !== camera || cameraHandler == null || !surfaceValid) {
                        false
                    } else {
                        captureSession = session
                        true
                    }
                }
                if (!accepted) {
                    runCatching { session.close() }
                    return
                }
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(surface)
                    }.build()
                    session.setRepeatingRequest(request, null, handler)
                    Log.i(TAG, "USB webcam preview session started: id=${camera.id}")
                } catch (e: Exception) {
                    val msg = "Failed to start repeating preview request"
                    Log.w(TAG, msg, e)
                    stopPreviewIfGeneration(gen)
                    notifyError(onError, msg)
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                val msg = "Failed to configure preview capture session for id=${camera.id}"
                Log.w(TAG, msg)
                runCatching { session.close() }
                stopPreviewIfGeneration(gen)
                notifyError(onError, msg)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val executor = Executor { command -> handler.post(command) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    executor,
                    stateCallback
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), stateCallback, handler)
            }
        } catch (e: Exception) {
            val msg = "Failed to create capture session for id=${camera.id}"
            Log.w(TAG, msg, e)
            stopPreviewIfGeneration(gen)
            notifyError(onError, msg)
        }
    }

    private fun ensureCameraHandlerLocked(): Handler {
        val existingThread = cameraThread
        val existingHandler = cameraHandler
        if (existingThread != null && existingThread.isAlive && existingHandler != null) {
            return existingHandler
        }
        val thread = HandlerThread("FerrousCamera2").apply { start() }
        val handler = Handler(thread.looper)
        cameraThread = thread
        cameraHandler = handler
        return handler
    }

    private fun detachPreviewLocked(): PreviewResources {
        previewGeneration++
        val resources = PreviewResources(
            session = captureSession,
            device = cameraDevice,
            thread = cameraThread,
            handler = cameraHandler
        )
        captureSession = null
        cameraDevice = null
        activeCameraId = null
        previewSurface = null
        return resources
    }

    private fun scheduleTeardown(resources: PreviewResources, quitThread: Boolean) {
        val session = resources.session
        val device = resources.device
        val thread = resources.thread
        val handler = resources.handler
        if (session == null && device == null && (!quitThread || thread == null)) {
            return
        }
        val task = Runnable {
            closeResources(session, device)
            if (quitThread) {
                thread?.quitSafely()
            }
        }
        if (handler != null && thread?.isAlive == true) {
            if (Thread.currentThread() === thread) {
                task.run()
            } else if (!handler.post(task)) {
                Thread(task, "FerrousCamera2-Teardown").apply {
                    isDaemon = true
                    start()
                }
            }
        } else {
            Thread(task, "FerrousCamera2-Teardown").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun closeResources(session: CameraCaptureSession?, device: CameraDevice?) {
        session?.let {
            runCatching { it.stopRepeating() }
            runCatching { it.close() }
        }
        device?.let {
            runCatching { it.close() }
        }
    }

    private fun notifyError(onError: ((String) -> Unit)?, message: String) {
        if (onError == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onError(message)
        } else {
            mainHandler.post { onError(message) }
        }
    }

    /** Returns the first detected external USB webcam ID, or null if none exist. */
    fun findExternalCameraId(): String? {
        return try {
            cameraManager.cameraIdList.firstOrNull { isExternalCamera(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enumerate cameras; falling back to audio-only", e)
            null
        }
    }

    private fun isExternalCamera(cameraId: String): Boolean {
        return try {
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            facing == CameraCharacteristics.LENS_FACING_EXTERNAL
        } catch (e: Exception) {
            Log.w(TAG, "Unable to inspect camera $cameraId", e)
            false
        }
    }

    companion object {
        private const val TAG = "Camera2Bridge"
    }
}
