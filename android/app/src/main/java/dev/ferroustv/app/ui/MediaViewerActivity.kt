package dev.ferroustv.app.ui

import android.content.ContentValues
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.ferroustv.app.R
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Full-screen edge-to-edge media lightbox (Google Stitch Screen 7) using a singleton [ExoPlayer]
 * bound to a [SurfaceView]. Masks codec-flush black frames with a poster-frame overlay until the
 * first frame renders.
 *
 * D-Pad controls: Left/Right ±10s seek, Center/Play-Pause toggle, Up/Down speed cycle (1.0×/1.5×/2.0×),
 * Back to close. Top header pills support Reply / Save / Forward focus traversal.
 */
class MediaViewerActivity : AppCompatActivity() {

    private lateinit var surfaceView: SurfaceView
    private lateinit var posterMask: ImageView
    private lateinit var topHeader: LinearLayout
    private lateinit var hudCard: LinearLayout
    private lateinit var scrubberRow: LinearLayout
    private lateinit var controlsRow: LinearLayout
    private lateinit var elapsedText: TextView
    private lateinit var totalText: TextView
    private lateinit var scrubber: ProgressBar
    private lateinit var captionText: TextView
    private lateinit var stateHintText: TextView
    private lateinit var playPauseButton: FrameLayout
    private lateinit var playPauseIcon: ImageView
    private lateinit var playPauseBg: GradientDrawable
    private lateinit var replayButton: FrameLayout
    private lateinit var forwardButton: FrameLayout
    private lateinit var speedBadge: TextView

    private val decodeExecutor = Executors.newSingleThreadExecutor()
    @Volatile
    private var posterDismissedOrVideoReady = false
    private var currentPosterBitmap: Bitmap? = null

    private var player: ExoPlayer? = null
    private var acquiredPlayerRef = false
    private var isVideo = false
    private val speeds = floatArrayOf(1.0f, 1.5f, 2.0f)
    private var speedIndex = 0
    private val uiHandler = Handler(Looper.getMainLooper())

    private val progressUpdater = object : Runnable {
        override fun run() {
            updateProgressUi()
            if (player?.isPlaying == true) {
                uiHandler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            posterDismissedOrVideoReady = true
            // Hide poster mask once the decoder presents the real frame (masks codec-flush black frame).
            posterMask.animate().alpha(0f).setDuration(120L).withEndAction {
                posterMask.visibility = View.GONE
            }.start()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updateHud()
            uiHandler.removeCallbacks(progressUpdater)
            if (isPlaying) {
                uiHandler.post(progressUpdater)
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            updateHud()
            updateProgressUi()
        }

        override fun onPlayerError(error: PlaybackException) {
            posterDismissedOrVideoReady = true
            uiHandler.removeCallbacks(progressUpdater)
            posterMask.animate().cancel()
            posterMask.visibility = View.GONE
            playPauseIcon.setImageResource(R.drawable.ic_play)
            stateHintText.text = "Playback error"
            val detail = error.message?.takeIf { it.isNotBlank() } ?: error.errorCodeName
            captionText.text = "Unable to play video: $detail"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val mediaUriStr = intent.getStringExtra(EXTRA_MEDIA_URI)
        val posterPath = intent.getStringExtra(EXTRA_POSTER_PATH)
        val caption = intent.getStringExtra(EXTRA_CAPTION)
        val senderName = intent.getStringExtra(EXTRA_SENDER_NAME) ?: "WhatsApp Media"
        isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)

        val root = FrameLayout(this).apply {
            setBackgroundColor(WA_BG_DARK)
            clipChildren = false
            clipToPadding = false
        }

        // 1. Edge-to-edge full-screen SurfaceView
        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(surfaceView)

        // 2. Poster frame mask (prevents black frame flash before first decoded frame)
        posterMask = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(WA_BG_DARK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(posterMask)

        // 3. Subtle top & bottom gradient scrims
        val topScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xD90B141A.toInt(), 0x550B141A, Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(136f),
                Gravity.TOP
            )
        }
        root.addView(topScrim)

        val bottomScrim = View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xE60B141A.toInt(), 0x660B141A, Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(210f),
                Gravity.BOTTOM
            )
        }
        root.addView(bottomScrim)

        // 4. Top header pills: Back + sender pill (left); Reply, Save, Forward (right)
        topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                topMargin = dp(24f)
                marginStart = dp(36f)
                marginEnd = dp(36f)
            }
        }

        val leftHeaderGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val backButton = createIconPillButton(R.drawable.ic_back, "Back") {
            finish()
        }
        leftHeaderGroup.addView(backButton)

        val senderPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = createGlassPillDrawable(WA_PILL_BG, 22f, WA_PILL_STROKE)
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(12f)
            }
        }

        val senderLabel = TextView(this).apply {
            text = senderName
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val mediaTypeDot = TextView(this).apply {
            text = if (isVideo) "  •  Video" else "  •  Photo"
            textSize = 13f
            setTextColor(WA_TEXT_SECONDARY)
            maxLines = 1
        }
        senderPill.addView(senderLabel)
        senderPill.addView(mediaTypeDot)
        leftHeaderGroup.addView(senderPill)

        val rightHeaderGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            clipChildren = false
            clipToPadding = false
        }

        val savePill = createLabeledPillButton(R.drawable.ic_download, "Save") {
            saveMediaToDevice(mediaUriStr)
        }
        rightHeaderGroup.addView(savePill)

        topHeader.addView(leftHeaderGroup)
        topHeader.addView(rightHeaderGroup)
        root.addView(topHeader)

        // 5. Bottom translucent HUD card (20dp radius, #E6202C33)
        hudCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            background = createGlassPillDrawable(WA_HUD_BG, 20f, WA_PILL_STROKE)
            setPadding(dp(24f), dp(16f), dp(24f), dp(16f))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                bottomMargin = dp(24f)
                marginStart = dp(36f)
                marginEnd = dp(36f)
            }
        }

        // Scrubber row: elapsed tabular clock + emerald ProgressBar + total tabular clock
        scrubberRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10f)
            }
        }

        elapsedText = TextView(this).apply {
            text = "00:00"
            textSize = 13f
            fontFeatureSettings = "tnum"
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
            minWidth = dp(48f)
        }

        scrubber = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressDrawable = createEmeraldScrubberDrawable()
            layoutParams = LinearLayout.LayoutParams(0, dp(6f), 1f).apply {
                marginStart = dp(12f)
                marginEnd = dp(12f)
            }
        }

        totalText = TextView(this).apply {
            text = "00:00"
            textSize = 13f
            fontFeatureSettings = "tnum"
            setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
            setTextColor(WA_TEXT_SECONDARY)
            gravity = Gravity.END
            minWidth = dp(48f)
        }

        scrubberRow.addView(elapsedText)
        scrubberRow.addView(scrubber)
        scrubberRow.addView(totalText)
        hudCard.addView(scrubberRow)

        // Caption line
        captionText = TextView(this).apply {
            text = caption?.takeIf { it.isNotBlank() } ?: if (isVideo) {
                "Shared video  •  Use D-Pad ◀ ▶ to seek"
            } else {
                "Press BACK to close"
            }
            textSize = 14f
            setTextColor(WA_TEXT_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12f)
            }
        }
        hudCard.addView(captionText)

        // Controls row: status hint (left), -10s / Play-Pause / +10s (center), speed pill (right)
        controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        stateHintText = TextView(this).apply {
            text = "Playing"
            textSize = 13f
            setTextColor(WA_TEXT_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val centerTransport = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }

        replayButton = createCircleIconButton(
            iconRes = R.drawable.ic_replay_10,
            contentDesc = "Rewind 10 seconds",
            sizeDp = 44f,
            fillColor = WA_SURFACE_ELEVATED,
            iconSizeDp = 22f
        ) {
            seekBy(-SEEK_STEP_MS)
        }

        val playPauseDrawable = createFocusableRingDrawable(WA_TEAL, 26f)
        playPauseBg = playPauseDrawable.fill
        playPauseIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_pause)
            imageTintList = ColorStateList.valueOf(WA_TEXT_PRIMARY)
            layoutParams = FrameLayout.LayoutParams(dp(26f), dp(26f), Gravity.CENTER)
        }
        playPauseButton = FrameLayout(this).apply {
            background = playPauseDrawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            contentDescription = "Play or pause"
            layoutParams = LinearLayout.LayoutParams(dp(52f), dp(52f)).apply {
                marginStart = dp(14f)
                marginEnd = dp(14f)
            }
            addView(playPauseIcon)
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, playPauseDrawable.ring, WA_GREEN)
            }
            setOnClickListener { togglePlayPause() }
        }

        forwardButton = createCircleIconButton(
            iconRes = R.drawable.ic_forward_10,
            contentDesc = "Forward 10 seconds",
            sizeDp = 44f,
            fillColor = WA_SURFACE_ELEVATED,
            iconSizeDp = 22f
        ) {
            seekBy(SEEK_STEP_MS)
        }

        centerTransport.addView(replayButton)
        centerTransport.addView(playPauseButton)
        centerTransport.addView(forwardButton)

        val rightControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val speedDrawable = createFocusableRingDrawable(WA_SURFACE_ELEVATED, 18f)
        speedBadge = TextView(this).apply {
            text = "1.0×"
            textSize = 14f
            fontFeatureSettings = "tnum"
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_GREEN)
            gravity = Gravity.CENTER
            background = speedDrawable.layer
            isFocusable = true
            isClickable = true
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, speedDrawable.ring, WA_GREEN)
            }
            setOnClickListener { cycleSpeed(+1) }
        }
        rightControls.addView(speedBadge)

        controlsRow.addView(stateHintText)
        controlsRow.addView(centerTransport)
        controlsRow.addView(rightControls)
        hudCard.addView(controlsRow)
        root.addView(hudCard)

        setContentView(root)

        if (isVideo && !posterPath.isNullOrBlank() && File(posterPath).exists()) {
            posterMask.visibility = View.VISIBLE
            posterMask.alpha = 1f
            decodeBitmapAsync(posterPath) { bmp ->
                if (!posterDismissedOrVideoReady && bmp != null) {
                    setPosterBitmap(bmp)
                } else {
                    bmp?.recycle()
                }
            }
        }

        if (!mediaUriStr.isNullOrBlank()) {
            val mediaUri = parseMediaUri(mediaUriStr)
            if (isVideo) {
                requestAudioFocusViaBridge()
                val exo = obtainSingletonPlayer(this)
                player = exo
                acquiredPlayerRef = true
                exo.addListener(playerListener)
                exo.setVideoSurfaceView(surfaceView)
                exo.setMediaItem(MediaItem.fromUri(mediaUri))
                exo.prepare()
                exo.playWhenReady = true
                playPauseButton.post { playPauseButton.requestFocus() }
                uiHandler.post(progressUpdater)
            } else {
                surfaceView.visibility = View.GONE
                val scheme = mediaUri.scheme?.lowercase(Locale.US)
                if (scheme == "content") {
                    decodeContentUriAsync(mediaUri) { bmp ->
                        if (bmp != null) {
                            setPosterBitmap(bmp)
                        } else {
                            captionText.text = "Unable to load image"
                        }
                    }
                } else {
                    val filePath = mediaUri.path ?: mediaUriStr
                    val file = File(filePath)
                    if (file.exists()) {
                        decodeBitmapAsync(file.absolutePath) { bmp ->
                            if (bmp != null) {
                                setPosterBitmap(bmp)
                            }
                        }
                    } else {
                        setPosterBitmap(null)
                        posterMask.setImageURI(mediaUri)
                    }
                }
                posterMask.visibility = View.VISIBLE
                posterMask.alpha = 1f
                scrubberRow.visibility = View.GONE
                controlsRow.visibility = View.GONE
                captionText.text = caption?.takeIf { it.isNotBlank() } ?: "Press BACK to close"
                backButton.post { backButton.requestFocus() }
            }
        } else {
            scrubberRow.visibility = View.GONE
            controlsRow.visibility = View.GONE
            backButton.post { backButton.requestFocus() }
        }
    }

    private fun createIconPillButton(
        iconRes: Int,
        contentDesc: String,
        onClick: () -> Unit
    ): FrameLayout {
        val drawable = createFocusableRingDrawable(WA_PILL_BG, 22f, WA_PILL_STROKE, 1f)
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(WA_TEXT_PRIMARY)
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        }
        return FrameLayout(this).apply {
            background = drawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            contentDescription = contentDesc
            layoutParams = LinearLayout.LayoutParams(dp(42f), dp(42f))
            addView(icon)
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, drawable.ring, WA_GREEN, WA_PILL_STROKE, 1f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createLabeledPillButton(
        iconRes: Int,
        label: String,
        onClick: () -> Unit
    ): LinearLayout {
        val drawable = createFocusableRingDrawable(WA_PILL_BG, 22f, WA_PILL_STROKE, 1f)
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(WA_TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(dp(18f), dp(18f)).apply {
                marginEnd = dp(8f)
            }
        }
        val text = TextView(this).apply {
            this.text = label
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(WA_TEXT_PRIMARY)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = drawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(10f)
            }
            addView(icon)
            addView(text)
            setOnFocusChangeListener { v, hasFocus ->
                applyUniformFocusRing(v, hasFocus, drawable.ring, WA_GREEN, WA_PILL_STROKE, 1f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createCircleIconButton(
        iconRes: Int,
        contentDesc: String,
        sizeDp: Float,
        fillColor: Int,
        iconSizeDp: Float,
        onClick: () -> Unit
    ): FrameLayout {
        val drawable = createFocusableRingDrawable(fillColor, sizeDp / 2f)
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(WA_TEXT_PRIMARY)
            layoutParams = FrameLayout.LayoutParams(dp(iconSizeDp), dp(iconSizeDp), Gravity.CENTER)
        }
        return FrameLayout(this).apply {
            background = drawable.layer
            isFocusable = true
            isClickable = true
            clipChildren = false
            clipToPadding = false
            contentDescription = contentDesc
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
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

    private fun createGlassPillDrawable(fillColor: Int, radiusDp: Float, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = FocusMemoryController.dpToPx(this@MediaViewerActivity, radiusDp)
            setColor(fillColor)
            setStroke(dp(1f), strokeColor)
        }
    }

    private fun createEmeraldScrubberDrawable(): LayerDrawable {
        val track = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = FocusMemoryController.dpToPx(this@MediaViewerActivity, 3f)
            setColor(0x4D97A5AE)
        }
        val fill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = FocusMemoryController.dpToPx(this@MediaViewerActivity, 3f)
            setColor(WA_TEAL)
        }
        val progress = ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(track, progress)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && isVideo) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    seekBy(-SEEK_STEP_MS)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    seekBy(SEEK_STEP_MS)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    togglePlayPause()
                    return true
                }
            }
            val focused = currentFocus
            val focusInHeader = isViewDescendantOf(focused, topHeader)
            val focusOnTransport = focused === replayButton ||
                focused === forwardButton ||
                focused === speedBadge ||
                focused === playPauseButton
            if (!focusInHeader && !focusOnTransport) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        seekBy(-SEEK_STEP_MS)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        seekBy(SEEK_STEP_MS)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (focused == null) {
                            togglePlayPause()
                            return true
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        cycleSpeed(+1)
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        cycleSpeed(-1)
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun parseMediaUri(raw: String): Uri {
        val parsed = Uri.parse(raw)
        return if (parsed.scheme.isNullOrBlank()) Uri.fromFile(File(raw)) else parsed
    }

    private fun decodeContentUriAsync(uri: Uri, onDecoded: (Bitmap?) -> Unit) {
        decodeExecutor.execute {
            val bitmap = try {
                decodeSampledContentUri(uri, MAX_IMAGE_DIM_PX, MAX_IMAGE_DIM_PX)
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            uiHandler.post {
                if (isFinishing || isDestroyed) {
                    bitmap?.recycle()
                    return@post
                }
                onDecoded(bitmap)
            }
        }
    }

    private fun decodeSampledContentUri(uri: Uri, maxWidth: Int, maxHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxWidth || bounds.outHeight / sampleSize > maxHeight) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
        }
    }

    private fun decodeBitmapAsync(path: String, onDecoded: (Bitmap?) -> Unit) {
        decodeExecutor.execute {
            val bitmap = try {
                decodeSampledBitmap(path, MAX_IMAGE_DIM_PX, MAX_IMAGE_DIM_PX)
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            uiHandler.post {
                if (isFinishing || isDestroyed) {
                    bitmap?.recycle()
                    return@post
                }
                onDecoded(bitmap)
            }
        }
    }

    private fun decodeSampledBitmap(path: String, maxWidth: Int, maxHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxWidth || bounds.outHeight / sampleSize > maxHeight) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun isViewDescendantOf(view: View?, ancestor: View): Boolean {
        var current = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, dur)
        exo.seekTo(target)
        updateProgressUi()
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
        updateHud()
    }

    private fun cycleSpeed(delta: Int) {
        speedIndex = (speedIndex + delta + speeds.size) % speeds.size
        val nextSpeed = speeds[speedIndex]
        player?.playbackParameters = PlaybackParameters(nextSpeed)
        speedBadge.text = formatSpeed(nextSpeed)
    }

    private fun updateHud() {
        val exo = player ?: return
        val isPlaying = exo.isPlaying
        playPauseIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        stateHintText.text = when {
            exo.playbackState == Player.STATE_BUFFERING -> "Buffering…"
            exo.playbackState == Player.STATE_ENDED -> "Ended"
            isPlaying -> "Playing"
            else -> "Paused"
        }
    }

    private fun updateProgressUi() {
        val exo = player ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.takeIf { it > 0L } ?: 0L
        elapsedText.text = formatTime(pos)
        totalText.text = formatTime(dur)
        scrubber.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun formatSpeed(speed: Float): String {
        return String.format(Locale.US, "%.1f×", speed)
    }

    private fun requestAudioFocusViaBridge() {
        (application as? dev.ferroustv.app.FerrousTvApp)?.audioFocusBridge?.requestMediaFocus(
            onFocusChange = { focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    uiHandler.post {
                        player?.pause()
                        updateHud()
                    }
                }
            }
        )
    }

    private fun abandonAudioFocusViaBridge() {
        (application as? dev.ferroustv.app.FerrousTvApp)?.audioFocusBridge?.abandonFocus()
    }

    override fun onPause() {
        uiHandler.removeCallbacks(progressUpdater)
        player?.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (isVideo && player?.isPlaying == true) {
            uiHandler.post(progressUpdater)
        }
    }

    private fun setPosterBitmap(bitmap: Bitmap?) {
        val old = currentPosterBitmap
        currentPosterBitmap = bitmap
        posterMask.setImageBitmap(bitmap)
        if (old != null && old !== bitmap && !old.isRecycled) {
            old.recycle()
        }
    }

    private fun saveMediaToDevice(mediaUriStr: String?) {
        if (mediaUriStr.isNullOrBlank()) {
            Toast.makeText(this, "No media available to save", Toast.LENGTH_SHORT).show()
            return
        }
        val mediaUri = parseMediaUri(mediaUriStr)
        val mimeType = if (isVideo) "video/mp4" else "image/jpeg"
        val defaultExt = if (isVideo) "mp4" else "jpg"
        val fileName = sanitizeFileName(mediaUri.lastPathSegment, defaultExt)

        if (decodeExecutor.isShutdown) return
        decodeExecutor.execute {
            val savedOk = runCatching {
                val inputStream = if (mediaUri.scheme.equals("content", ignoreCase = true)) {
                    contentResolver.openInputStream(mediaUri)
                } else {
                    val file = File(mediaUri.path ?: mediaUriStr)
                    if (file.exists()) file.inputStream() else null
                } ?: return@runCatching false

                inputStream.use { src ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val collection = if (isVideo) {
                            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        } else {
                            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        }
                        val values = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                            put(
                                MediaStore.MediaColumns.RELATIVE_PATH,
                                if (isVideo) "${Environment.DIRECTORY_MOVIES}/FerrousTV"
                                else "${Environment.DIRECTORY_PICTURES}/FerrousTV"
                            )
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                        val destUri = contentResolver.insert(collection, values)
                        if (destUri != null) {
                            val copied = contentResolver.openOutputStream(destUri)?.use { dst ->
                                src.copyTo(dst)
                                true
                            } ?: false
                            if (copied) {
                                values.clear()
                                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                                contentResolver.update(destUri, values, null, null)
                                return@runCatching true
                            } else {
                                contentResolver.delete(destUri, null, null)
                            }
                        }
                        // Fallback to app Downloads directory if MediaStore insert fails
                        val downloadsDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                        val outFile = File(downloadsDir, fileName)
                        outFile.outputStream().use { dst -> src.copyTo(dst) }
                        true
                    } else {
                        val downloadsDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                        val outFile = File(downloadsDir, fileName)
                        outFile.outputStream().use { dst -> src.copyTo(dst) }
                        true
                    }
                }
            }.getOrDefault(false)

            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                val msg = if (savedOk) "Saved to device" else "Unable to save media"
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sanitizeFileName(rawSegment: String?, defaultExt: String): String {
        val base = rawSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace("..", "_")
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.trim('_', '.', ' ')
            .orEmpty()
        return if (base.isBlank() || base == "." || base == "..") {
            "ferroustv_${System.currentTimeMillis()}.$defaultExt"
        } else {
            base
        }
    }

    override fun onDestroy() {
        posterDismissedOrVideoReady = true
        decodeExecutor.shutdownNow()
        uiHandler.removeCallbacksAndMessages(null)
        posterMask.animate().cancel()
        setPosterBitmap(null)
        player?.let { exo ->
            exo.removeListener(playerListener)
            exo.clearVideoSurfaceView(surfaceView)
            exo.playbackParameters = PlaybackParameters.DEFAULT
            exo.stop()
            exo.clearMediaItems()
        }
        player = null
        if (acquiredPlayerRef) {
            acquiredPlayerRef = false
            releaseSingletonPlayerRef()
        }
        abandonAudioFocusViaBridge()
        super.onDestroy()
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(this, dp).toInt()

    companion object {
        const val EXTRA_MEDIA_URI = "extra_media_uri"
        const val EXTRA_POSTER_PATH = "extra_poster_path"
        const val EXTRA_CAPTION = "extra_caption"
        const val EXTRA_SENDER_NAME = "extra_sender_name"
        const val EXTRA_IS_VIDEO = "extra_is_video"

        private const val SEEK_STEP_MS = 10_000L
        private const val PROGRESS_TICK_MS = 250L
        private const val MAX_IMAGE_DIM_PX = 1920

        private const val WA_BG_DARK = 0xFF0B141A.toInt()
        private const val WA_HUD_BG = 0xE6202C33.toInt()
        private const val WA_PILL_BG = 0xCC202C33.toInt()
        private const val WA_SURFACE_ELEVATED = 0xFF2A3942.toInt()
        private const val WA_PILL_STROKE = 0x26E9EDEF
        private const val WA_TEAL = 0xFF00A884.toInt()
        private const val WA_GREEN = 0xFF25D366.toInt()
        private const val WA_TEXT_PRIMARY = 0xFFE9EDEF.toInt()
        private const val WA_TEXT_SECONDARY = 0xFF97A5AE.toInt()

        @Volatile
        private var singletonPlayer: ExoPlayer? = null

        @Volatile
        private var singletonPlayerRefCount: Int = 0

        @Synchronized
        fun obtainSingletonPlayer(context: Context): ExoPlayer {
            val exo = singletonPlayer ?: ExoPlayer.Builder(context.applicationContext).build().also {
                singletonPlayer = it
            }
            singletonPlayerRefCount += 1
            return exo
        }

        @Synchronized
        fun releaseSingletonPlayerRef() {
            if (singletonPlayerRefCount > 0) {
                singletonPlayerRefCount -= 1
            }
            if (singletonPlayerRefCount == 0) {
                releaseSingletonPlayer()
            }
        }

        @Synchronized
        fun releaseSingletonPlayer() {
            val exo = singletonPlayer ?: return
            singletonPlayer = null
            singletonPlayerRefCount = 0
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching {
                    exo.stop()
                    exo.clearMediaItems()
                    exo.release()
                }
            } else {
                Handler(Looper.getMainLooper()).post {
                    runCatching {
                        exo.stop()
                        exo.clearMediaItems()
                        exo.release()
                    }
                }
            }
        }
    }
}
