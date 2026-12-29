package dev.ferroustv.app.ui

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.LayerDrawable
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Rational
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.ferroustv.app.FerrousTvApp
import dev.ferroustv.app.R
import dev.ferroustv.app.bridge.NativeEngine
import dev.ferroustv.app.bridge.WireCodec
import dev.ferroustv.app.service.FerrousTvCallService
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Full-screen incoming/active/outgoing VoIP call UI (Google Stitch Screen 8) with:
 * - Full-bleed `#0B141A` backdrop + remote video [SurfaceView]
 * - Top-left translucent caller info pill (live green dot, caller name, `ic_nav_lock`, tabular timer)
 * - Top-right compact `PiP Mode Preview` badge card with vector mini-frame indicator
 * - Bottom-right rounded `16:9` `You` self-view webcam PIP tile (via `Camera2Bridge`) with crisp `2dp` white border
 * - Bottom centered translucent pill dock (`#E6202C33`): Mute, Camera, TV Speakers route, Minimize to PiP, Hang Up
 * - Android TV **Communication PiP** (`PictureInPictureParams`, `RemoteAction` Mute/Hangup,
 *   and chrome stripping during PiP transitions).
 */
class CallActivity : AppCompatActivity() {

    private lateinit var remoteSurface: SurfaceView
    private lateinit var selfPipTile: FrameLayout
    private lateinit var selfPreviewSurface: SurfaceView
    private lateinit var callerInfoPill: LinearLayout
    private lateinit var pipPreviewCard: LinearLayout
    private lateinit var callerNameView: TextView
    private lateinit var callTimerView: TextView
    private lateinit var controlDock: LinearLayout
    private lateinit var muteButton: FrameLayout
    private lateinit var muteBg: GradientDrawable
    private lateinit var cameraButton: FrameLayout
    private lateinit var cameraBg: GradientDrawable
    private lateinit var routeLabel: TextView

    private enum class LegacyRouteKind { SPEAKER, BLUETOOTH_SCO, WIRED_HEADSET, EARPIECE }

    private data class AudioRoute(
        val label: String,
        val device: AudioDeviceInfo? = null,
        val legacyKind: LegacyRouteKind = LegacyRouteKind.SPEAKER
    )

    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var isMuted = false
    private var isCameraOn = false
    private var audioRouteIndex = 0
    private var audioRoutes: List<AudioRoute> = listOf(AudioRoute("TV Speakers"))
    private var modifiedAudioMode = false
    private var callId: String? = null
    private var callStartElapsedMs = 0L
    private val timerHandler = Handler(Looper.getMainLooper())

    private val selfSurfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (isCameraOn) {
                startUsbWebcamPreview()
            }
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            (application as? FerrousTvApp)?.camera2Bridge?.stopPreview()
        }
    }

    private val callTimerTick = object : Runnable {
        override fun run() {
            val elapsedSec = ((SystemClock.elapsedRealtime() - callStartElapsedMs) / 1000L).coerceAtLeast(0L)
            callTimerView.text = "${formatDuration(elapsedSec)} • End-to-end encrypted"
            timerHandler.postDelayed(this, 1000L)
        }
    }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_PIP_MUTE -> toggleMute()
                ACTION_PIP_HANGUP -> endCall()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        callId = intent.getStringExtra(EXTRA_CALL_ID)
        val callerName = intent.getStringExtra(EXTRA_CALLER_NAME) ?: "WhatsApp Call"
        val callState = intent.getStringExtra(EXTRA_CALL_STATE) ?: "Active Call"
        callStartElapsedMs = savedInstanceState?.getLong(STATE_CALL_START_ELAPSED_MS, 0L)
            ?.takeIf { it > 0L }
            ?: SystemClock.elapsedRealtime()

        val root = FrameLayout(this).apply {
            setBackgroundColor(WA_BG_DARK)
            clipChildren = false
            clipToPadding = false
        }

        // 1. Full-bleed remote video SurfaceView
        remoteSurface = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(remoteSurface)

        // 2. Subtle top & bottom gradient scrims
        val topScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC0B141A.toInt(), 0x440B141A, Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(132f),
                Gravity.TOP
            )
        }
        root.addView(topScrim)

        val bottomScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xD90B141A.toInt(), 0x550B141A, Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(170f),
                Gravity.BOTTOM
            )
        }
        root.addView(bottomScrim)

        // 3. Top-left translucent caller info pill (live green dot + name + lock + tabular timer)
        callerInfoPill = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createGlassDrawable(WA_HUD_BG, 20f, WA_PILL_STROKE)
            setPadding(dp(18f), dp(12f), dp(22f), dp(12f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = dp(24f)
                marginStart = dp(36f)
            }
        }

        val callerTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val liveDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(WA_GREEN)
            }
            layoutParams = LinearLayout.LayoutParams(dp(9f), dp(9f)).apply {
                marginEnd = dp(10f)
            }
        }

        callerNameView = TextView(this).apply {
            text = callerName
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        callerTopRow.addView(liveDot)
        callerTopRow.addView(callerNameView)
        callerInfoPill.addView(callerTopRow)

        val encryptionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3f)
            }
        }

        val lockIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_nav_lock)
            imageTintList = ColorStateList.valueOf(WA_TEXT_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(dp(13f), dp(13f)).apply {
                marginEnd = dp(6f)
            }
        }

        callTimerView = TextView(this).apply {
            text = if (callState.equals("Active Call", ignoreCase = true)) {
                "00:00 • End-to-end encrypted"
            } else {
                "$callState • End-to-end encrypted"
            }
            textSize = 12f
            fontFeatureSettings = "tnum"
            setTextColor(WA_TEXT_SECONDARY)
            maxLines = 1
        }

        encryptionRow.addView(lockIcon)
        encryptionRow.addView(callTimerView)
        callerInfoPill.addView(encryptionRow)
        root.addView(callerInfoPill)

        // 4. Top-right compact "PiP Mode Preview" badge card
        val pipCardDrawable = createFocusableRingDrawable(WA_HUD_BG, 14f, WA_PILL_STROKE, 1f)
        pipPreviewCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pipCardDrawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(12f), dp(9f), dp(14f), dp(9f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(24f)
                marginEnd = dp(36f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, pipCardDrawable.ring, WA_GREEN, WA_PILL_STROKE, 1f)
            }
            setOnClickListener { enterCallPip() }
        }

        val miniFrame = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(4f).toFloat()
                setColor(WA_BG_DARK)
                setStroke(dp(1.5f), WA_TEXT_SECONDARY)
            }
            layoutParams = LinearLayout.LayoutParams(dp(34f), dp(22f)).apply {
                marginEnd = dp(10f)
            }
        }
        val miniPipWindow = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(2f).toFloat()
                setColor(WA_TEAL)
            }
            layoutParams = FrameLayout.LayoutParams(dp(12f), dp(8f), Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(2.5f)
                marginEnd = dp(2.5f)
            }
        }
        miniFrame.addView(miniPipWindow)

        val pipPreviewTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val pipPreviewTitle = TextView(this).apply {
            text = "PiP Mode Preview"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
        }
        val pipPreviewSub = TextView(this).apply {
            text = "16:9 mini window"
            textSize = 10f
            setTextColor(WA_TEXT_SECONDARY)
        }
        pipPreviewTextCol.addView(pipPreviewTitle)
        pipPreviewTextCol.addView(pipPreviewSub)

        pipPreviewCard.addView(miniFrame)
        pipPreviewCard.addView(pipPreviewTextCol)
        root.addView(pipPreviewCard)

        // 5. Bottom-right rounded "You" self-view webcam PIP tile (16:9, crisp 2dp white border)
        val tileRadiusPx = FocusMemoryController.dpToPx(this, 14f)
        selfPipTile = FrameLayout(this).apply {
            visibility = View.GONE
            alpha = 0f
            elevation = FocusMemoryController.dpToPx(this@CallActivity, 6f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = tileRadiusPx
                setColor(WA_SURFACE)
                setStroke(dp(2f), Color.WHITE)
            }
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, tileRadiusPx)
                }
            }
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(dp(192f), dp(108f), Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(108f)
                marginEnd = dp(36f)
            }
        }

        selfPreviewSurface = SurfaceView(this).apply {
            setZOrderMediaOverlay(true)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            holder.addCallback(selfSurfaceCallback)
        }
        selfPipTile.addView(selfPreviewSurface)

        val selfPipBorderOverlay = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = tileRadiusPx
                setColor(Color.TRANSPARENT)
                setStroke(dp(2f), Color.WHITE)
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        selfPipTile.addView(selfPipBorderOverlay)

        val youBadge = TextView(this).apply {
            text = "You"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
            background = createGlassDrawable(0xB30B141A.toInt(), 10f, 0x33FFFFFF)
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply {
                bottomMargin = dp(8f)
                marginStart = dp(8f)
            }
        }
        selfPipTile.addView(youBadge)
        root.addView(selfPipTile)

        // 6. Bottom centered translucent pill dock (#E6202C33)
        controlDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            background = createGlassDrawable(WA_HUD_BG, 36f, WA_PILL_STROKE)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            elevation = FocusMemoryController.dpToPx(this@CallActivity, 8f)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(26f)
            }
        }

        // Mute circular button
        val muteDrawable = createFocusableRingDrawable(WA_SURFACE_ELEVATED, 25f)
        muteBg = muteDrawable.fill
        muteButton = createCircleDockButton(R.drawable.ic_mic, "Toggle microphone mute", muteDrawable, addStartMargin = false) {
            toggleMute()
        }

        // Camera circular button
        val cameraDrawable = createFocusableRingDrawable(WA_SURFACE_ELEVATED, 25f)
        cameraBg = cameraDrawable.fill
        cameraButton = createCircleDockButton(R.drawable.ic_video, "Toggle camera", cameraDrawable) {
            toggleCamera()
        }

        // TV Speakers audio route pill
        audioRoutes = queryAvailableAudioRoutes()
        audioRouteIndex = 0
        val routeDrawable = createFocusableRingDrawable(WA_SURFACE_ELEVATED, 25f)
        val routePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = routeDrawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(18f), dp(13f), dp(18f), dp(13f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(50f)
            ).apply {
                marginStart = dp(10f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, routeDrawable.ring, WA_GREEN)
            }
            setOnClickListener {
                val refreshed = queryAvailableAudioRoutes()
                val currentLabel = audioRoutes.getOrNull(audioRouteIndex)?.label
                audioRoutes = refreshed
                val currentIdx = refreshed.indexOfFirst { it.label == currentLabel }.takeIf { it >= 0 } ?: 0
                audioRouteIndex = (currentIdx + 1) % audioRoutes.size
                val selected = audioRoutes[audioRouteIndex]
                applyAudioRoute(selected)
                routeLabel.text = selected.label
            }
        }
        val routeIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_tv_speaker)
            imageTintList = ColorStateList.valueOf(WA_TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply {
                marginEnd = dp(8f)
            }
        }
        routeLabel = TextView(this).apply {
            text = audioRoutes[audioRouteIndex].label
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
            maxLines = 1
        }
        routePill.addView(routeIcon)
        routePill.addView(routeLabel)

        // Minimize to PiP circular button
        val pipDrawable = createFocusableRingDrawable(WA_SURFACE_ELEVATED, 25f)
        val pipButton = createCircleDockButton(R.drawable.ic_pip, "Minimize to picture-in-picture", pipDrawable) {
            enterCallPip()
        }

        // Hang Up red pill (#EA4335)
        val hangupDrawable = createFocusableRingDrawable(WA_DANGER, 25f)
        val hangupPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = hangupDrawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(20f), dp(13f), dp(22f), dp(13f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(50f)
            ).apply {
                marginStart = dp(12f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, hangupDrawable.ring, Color.WHITE)
            }
            setOnClickListener { endCall() }
        }
        val hangupIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_call_end)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dp(20f), dp(20f)).apply {
                marginEnd = dp(8f)
            }
        }
        val hangupLabel = TextView(this).apply {
            text = "Hang Up"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
        }
        hangupPill.addView(hangupIcon)
        hangupPill.addView(hangupLabel)

        controlDock.addView(muteButton)
        controlDock.addView(cameraButton)
        controlDock.addView(routePill)
        controlDock.addView(pipButton)
        controlDock.addView(hangupPill)
        root.addView(controlDock)

        setContentView(root)
        muteButton.post { muteButton.requestFocus() }

        val filter = IntentFilter().apply {
            addAction(ACTION_PIP_MUTE)
            addAction(ACTION_PIP_HANGUP)
        }
        ContextCompat.registerReceiver(this, pipActionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        if (callState.equals("Active Call", ignoreCase = true)) {
            (application as? FerrousTvApp)?.audioFocusBridge?.requestVoipFocus()
            timerHandler.post(callTimerTick)
        }
        observeExternalCamera()
        updatePipParams()
    }

    private fun createCircleDockButton(
        iconRes: Int,
        contentDesc: String,
        drawable: FocusablePillDrawable,
        addStartMargin: Boolean = true,
        onClick: () -> Unit
    ): FrameLayout {
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(WA_TEXT_PRIMARY)
            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
        }
        return FrameLayout(this).apply {
            background = drawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            contentDescription = contentDesc
            layoutParams = LinearLayout.LayoutParams(dp(50f), dp(50f)).apply {
                if (addStartMargin) marginStart = dp(10f)
            }
            addView(icon)
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, drawable.ring, WA_GREEN)
            }
            setOnClickListener { onClick() }
        }
    }

    private data class FocusablePillDrawable(
        val layer: LayerDrawable,
        val fill: GradientDrawable,
        val ring: GradientDrawable
    )

    private fun createFocusableRingDrawable(
        fillColor: Int,
        radiusDp: Float,
        unfocusedStrokeColor: Int = Color.TRANSPARENT,
        unfocusedStrokeDp: Float = 0f
    ): FocusablePillDrawable {
        val radiusPx = FocusMemoryController.dpToPx(this, radiusDp)
        val focusStrokePx = dp(2f).coerceAtLeast(2)
        val insetPx = (focusStrokePx + 1) / 2
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
        }
        val unfocusedStrokePx = if (unfocusedStrokeDp > 0f && unfocusedStrokeColor != Color.TRANSPARENT) {
            dp(unfocusedStrokeDp).coerceAtLeast(1)
        } else {
            0
        }
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (radiusPx - insetPx).coerceAtLeast(0f)
            setColor(Color.TRANSPARENT)
            setStroke(
                unfocusedStrokePx,
                if (unfocusedStrokePx > 0) unfocusedStrokeColor else Color.TRANSPARENT
            )
        }
        val layer = LayerDrawable(arrayOf(fill, ring)).apply {
            setLayerInset(1, insetPx, insetPx, insetPx, insetPx)
        }
        return FocusablePillDrawable(layer, fill, ring)
    }

    private fun applyUniformFocusRing(
        view: View,
        hasFocus: Boolean,
        ringDrawable: GradientDrawable,
        focusColor: Int,
        unfocusedStrokeColor: Int = Color.TRANSPARENT,
        unfocusedStrokeDp: Float = 0f
    ) {
        FocusMemoryController.applyFocusAnimation(view, hasFocus)
        if (hasFocus) {
            ringDrawable.setStroke(dp(2f).coerceAtLeast(2), focusColor)
        } else {
            val strokePx = if (unfocusedStrokeDp > 0f && unfocusedStrokeColor != Color.TRANSPARENT) {
                dp(unfocusedStrokeDp).coerceAtLeast(1)
            } else {
                0
            }
            ringDrawable.setStroke(strokePx, if (strokePx > 0) unfocusedStrokeColor else Color.TRANSPARENT)
        }
    }

    private fun createGlassDrawable(fillColor: Int, radiusDp: Float, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = FocusMemoryController.dpToPx(this@CallActivity, radiusDp)
            setColor(fillColor)
            setStroke(dp(1f), strokeColor)
        }
    }

    private fun formatDuration(totalSeconds: Long): String {
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_CALL_START_ELAPSED_MS, callStartElapsedMs)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_CALL_ID)?.let { callId = it }
        intent.getStringExtra(EXTRA_CALLER_NAME)?.let { name ->
            callerNameView.text = name
        }
        val newState = intent.getStringExtra(EXTRA_CALL_STATE)
        if (newState != null) {
            if (newState.equals("Active Call", ignoreCase = true)) {
                timerHandler.removeCallbacks(callTimerTick)
                timerHandler.post(callTimerTick)
            } else {
                timerHandler.removeCallbacks(callTimerTick)
                callTimerView.text = "$newState • End-to-end encrypted"
            }
        }
    }

    private fun toggleMute() {
        isMuted = !isMuted
        muteBg.setColor(if (isMuted) WA_DANGER else WA_SURFACE_ELEVATED)
        muteButton.contentDescription = if (isMuted) "Unmute microphone" else "Mute microphone"
        val activeCallId = callId
        if (!activeCallId.isNullOrEmpty() && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeSetCallMuted(activeCallId, isMuted))
        }
        updatePipParams()
    }

    private fun toggleCamera() {
        isCameraOn = !isCameraOn
        cameraBg.setColor(if (isCameraOn) WA_TEAL else WA_SURFACE_ELEVATED)
        cameraButton.contentDescription = if (isCameraOn) "Turn camera off" else "Turn camera on"

        selfPipTile.animate().cancel()
        if (isCameraOn) {
            val bridge = (application as? FerrousTvApp)?.camera2Bridge
            bridge?.start()
            if (bridge?.externalCameraId?.value == null) {
                fallbackToAudioOnly("No USB webcam detected — audio-only call")
                return
            }
            selfPipTile.visibility = View.VISIBLE
            selfPipTile.animate().alpha(1f).setDuration(180L).start()
            startUsbWebcamPreview()
        } else {
            selfPipTile.animate().alpha(0f).setDuration(150L).withEndAction {
                selfPipTile.visibility = View.GONE
            }.start()
            stopUsbWebcamPreview()
        }

        val activeCallId = callId
        if (!activeCallId.isNullOrEmpty() && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeSetCallCamera(activeCallId, isCameraOn))
        }
    }

    private fun observeExternalCamera() {
        val bridge = (application as? FerrousTvApp)?.camera2Bridge ?: return
        bridge.start()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                bridge.externalCameraId.collect { cameraId ->
                    if (!isCameraOn) return@collect
                    if (cameraId != null) {
                        startUsbWebcamPreview()
                    } else {
                        fallbackToAudioOnly("No USB webcam detected — audio-only call")
                    }
                }
            }
        }
    }

    private fun startUsbWebcamPreview() {
        val bridge = (application as? FerrousTvApp)?.camera2Bridge ?: run {
            fallbackToAudioOnly("No USB webcam detected — audio-only call")
            return
        }
        if (bridge.externalCameraId.value == null) {
            fallbackToAudioOnly("No USB webcam detected — audio-only call")
            return
        }
        val surface = selfPreviewSurface.holder.surface
        if (surface == null || !surface.isValid) return
        val started = bridge.startPreview(surface)
        if (!started) {
            fallbackToAudioOnly("Camera unavailable — audio-only call")
        }
    }

    private fun fallbackToAudioOnly(message: String) {
        isCameraOn = false
        cameraBg.setColor(WA_SURFACE_ELEVATED)
        cameraButton.contentDescription = "Turn camera on"
        selfPipTile.animate().cancel()
        selfPipTile.alpha = 0f
        selfPipTile.visibility = View.GONE
        (application as? FerrousTvApp)?.camera2Bridge?.stopPreview()
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun queryAvailableAudioRoutes(): List<AudioRoute> {
        val routes = mutableListOf<AudioRoute>()
        val seenLabels = mutableSetOf<String>()

        fun addRoute(route: AudioRoute) {
            if (seenLabels.add(route.label)) {
                routes.add(route)
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = runCatching { audioManager.availableCommunicationDevices }.getOrDefault(emptyList())
            for (device in devices) {
                val label = audioDeviceLabel(device)
                addRoute(AudioRoute(label = label, device = device))
            }
        } else {
            val outputs = runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            }.getOrDefault(emptyArray())
            for (device in outputs) {
                when (device.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ->
                        addRoute(AudioRoute("TV Speakers", device, LegacyRouteKind.SPEAKER))
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO ->
                        addRoute(AudioRoute("Bluetooth", device, LegacyRouteKind.BLUETOOTH_SCO))
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES ->
                        addRoute(AudioRoute("Wired Headset", device, LegacyRouteKind.WIRED_HEADSET))
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_DEVICE ->
                        addRoute(AudioRoute("USB Headset", device, LegacyRouteKind.WIRED_HEADSET))
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ->
                        addRoute(AudioRoute("Earpiece", device, LegacyRouteKind.EARPIECE))
                }
            }
        }

        if (routes.isEmpty()) {
            routes.add(AudioRoute("TV Speakers", null, LegacyRouteKind.SPEAKER))
        }
        return routes
    }

    private fun audioDeviceLabel(device: AudioDeviceInfo): String = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "TV Speakers"
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI ARC"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth"
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Headset"
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headset"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        else -> device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Audio Output"
    }

    @Suppress("DEPRECATION")
    private fun applyAudioRoute(route: AudioRoute) {
        runCatching {
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                modifiedAudioMode = true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val target = route.device
                if (target != null) {
                    val ok = audioManager.setCommunicationDevice(target)
                    if (!ok) {
                        Toast.makeText(this, "Could not switch to ${route.label}", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    audioManager.clearCommunicationDevice()
                }
            } else {
                when (route.legacyKind) {
                    LegacyRouteKind.BLUETOOTH_SCO -> {
                        audioManager.isSpeakerphoneOn = false
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                    }
                    LegacyRouteKind.SPEAKER -> {
                        if (audioManager.isBluetoothScoOn) {
                            audioManager.isBluetoothScoOn = false
                            audioManager.stopBluetoothSco()
                        }
                        audioManager.isSpeakerphoneOn = true
                    }
                    LegacyRouteKind.WIRED_HEADSET,
                    LegacyRouteKind.EARPIECE -> {
                        if (audioManager.isBluetoothScoOn) {
                            audioManager.isBluetoothScoOn = false
                            audioManager.stopBluetoothSco()
                        }
                        audioManager.isSpeakerphoneOn = false
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resetAudioRouting() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                if (audioManager.isBluetoothScoOn) {
                    audioManager.isBluetoothScoOn = false
                    audioManager.stopBluetoothSco()
                }
                audioManager.isSpeakerphoneOn = false
            }
            if (modifiedAudioMode) {
                audioManager.mode = AudioManager.MODE_NORMAL
                modifiedAudioMode = false
            }
        }
    }

    private fun stopUsbWebcamPreview() {
        (application as? FerrousTvApp)?.camera2Bridge?.stopPreview()
    }

    private fun buildPipParams(): PictureInPictureParams {
        val actions = ArrayList<RemoteAction>()
        val mutePending = PendingIntent.getBroadcast(
            this, 10, Intent(ACTION_PIP_MUTE).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val hangupPending = PendingIntent.getBroadcast(
            this, 11, Intent(ACTION_PIP_HANGUP).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        actions.add(
            RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_mic),
                if (isMuted) "Unmute" else "Mute",
                "Toggle microphone mute",
                mutePending
            )
        )
        actions.add(
            RemoteAction(
                Icon.createWithResource(this, R.drawable.ic_call_end),
                "Hang Up",
                "End WhatsApp call",
                hangupPending
            )
        )
        return PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(actions)
            .build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { setPictureInPictureParams(buildPipParams()) }
        }
    }

    private fun enterCallPip() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val entered = runCatching { enterPictureInPictureMode(buildPipParams()) }.getOrDefault(false)
            if (entered) {
                applyPipChrome(true)
            }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        applyPipChrome(isInPictureInPictureMode)
    }

    private fun applyPipChrome(compact: Boolean) {
        val vis = if (compact) View.GONE else View.VISIBLE
        callerInfoPill.visibility = vis
        pipPreviewCard.visibility = vis
        controlDock.visibility = vis
        if (compact) {
            selfPipTile.animate().cancel()
            selfPipTile.visibility = View.GONE
        } else if (isCameraOn) {
            selfPipTile.alpha = 1f
            selfPipTile.visibility = View.VISIBLE
        }
    }

    private fun endCall() {
        val activeCallId = callId
        if (!activeCallId.isNullOrEmpty() && NativeEngine.isInitialized) {
            NativeEngine.sendCommand(WireCodec.encodeHangupCall(activeCallId))
        }
        timerHandler.removeCallbacksAndMessages(null)
        stopUsbWebcamPreview()
        stopService(Intent(this, FerrousTvCallService::class.java))
        finish()
    }

    override fun onDestroy() {
        timerHandler.removeCallbacksAndMessages(null)
        selfPipTile.animate().cancel()
        if (::selfPreviewSurface.isInitialized) {
            selfPreviewSurface.holder.removeCallback(selfSurfaceCallback)
        }
        runCatching { unregisterReceiver(pipActionReceiver) }
        stopUsbWebcamPreview()
        resetAudioRouting()
        (application as? FerrousTvApp)?.audioFocusBridge?.abandonFocus()
        super.onDestroy()
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(this, dp).toInt()

    companion object {
        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_CALLER_NAME = "extra_caller_name"
        const val EXTRA_CALL_STATE = "extra_call_state"
        const val ACTION_PIP_MUTE = "dev.ferroustv.app.action.PIP_MUTE"
        const val ACTION_PIP_HANGUP = "dev.ferroustv.app.action.PIP_HANGUP"
        private const val STATE_CALL_START_ELAPSED_MS = "state_call_start_elapsed_ms"

        private const val WA_BG_DARK = 0xFF0B141A.toInt()
        private const val WA_SURFACE = 0xFF202C33.toInt()
        private const val WA_HUD_BG = 0xE6202C33.toInt()
        private const val WA_SURFACE_ELEVATED = 0xFF2A3942.toInt()
        private const val WA_PILL_STROKE = 0x26E9EDEF
        private const val WA_TEAL = 0xFF00A884.toInt()
        private const val WA_GREEN = 0xFF25D366.toInt()
        private const val WA_DANGER = 0xFFEA4335.toInt()
        private const val WA_TEXT_PRIMARY = 0xFFE9EDEF.toInt()
        private const val WA_TEXT_SECONDARY = 0xFF97A5AE.toInt()
    }
}
