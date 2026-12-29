package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.ferroustv.app.R

/**
 * zapfast `voice_bar.rs` styled `44dp` persistent mini voice playback strip
 * placed directly beneath the conversation header.
 *
 * Layout:
 * - Left circular `accent @ 12%` Play/Pause button (`R.drawable.ic_play` / `ic_pause`)
 * - Single-line title
 * - Tabular elapsed timer (`0:14 / 0:42`)
 * - Right circular `X` stop button (`R.drawable.ic_close`)
 * - Razor-thin `2dp` bottom-edge `#00A884` progress line
 */
class VoiceMiniBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    private val onSeekBack: () -> Unit = {},
    private val onSeekForward: () -> Unit = {}
) : FrameLayout(context, attrs, defStyleAttr) {

    var onPlayPauseClick: (() -> Unit)? = null
    var onSeekBackClick: (() -> Unit)? = null
    var onSeekForwardClick: (() -> Unit)? = null
    var onSpeedClick: (() -> Unit)? = null
    var onStopClick: (() -> Unit)? = null

    val isPlayingState: Boolean
        get() = isCurrentlyPlaying

    private val seekBackButton: ImageButton
    private val playPauseButton: ImageButton
    private val seekForwardButton: ImageButton
    private val titleView: TextView
    private val speedButton: TextView
    private val elapsedView: TextView
    private val stopButton: ImageButton
    private val progressTrack: View
    private val progressFill: View

    private var isLightTheme = false
    private var isCurrentlyPlaying = false
    private var currentProgress = 0f

    init {
        visibility = View.GONE
        val barHeight = FocusMemoryController.dpToPxInt(context, 44f)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, barHeight)
        clipChildren = false
        clipToPadding = false

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            val hPad = FocusMemoryController.dpToPxInt(context, 12f)
            setPadding(hPad, 0, hPad, FocusMemoryController.dpToPxInt(context, 2f))
        }

        val btnSize = FocusMemoryController.dpToPxInt(context, 30f)
        val iconPad = FocusMemoryController.dpToPxInt(context, 6f)
        val smallGap = FocusMemoryController.dpToPxInt(context, 4f)

        seekBackButton = ImageButton(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(iconPad, iconPad, iconPad, iconPad)
            contentDescription = "Rewind 10 seconds"
            setOnClickListener { (onSeekBackClick ?: onSeekBack).invoke() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        row.addView(
            seekBackButton,
            LinearLayout.LayoutParams(btnSize, btnSize).apply { marginEnd = smallGap }
        )

        playPauseButton = ImageButton(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(iconPad, iconPad, iconPad, iconPad)
            contentDescription = "Play or pause voice note"
            setOnClickListener { onPlayPauseClick?.invoke() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        row.addView(playPauseButton, LinearLayout.LayoutParams(btnSize, btnSize))

        seekForwardButton = ImageButton(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(iconPad, iconPad, iconPad, iconPad)
            contentDescription = "Forward 10 seconds"
            setOnClickListener { (onSeekForwardClick ?: onSeekForward).invoke() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        row.addView(
            seekForwardButton,
            LinearLayout.LayoutParams(btnSize, btnSize).apply { marginStart = smallGap }
        )

        titleView = TextView(context).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            val lp = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = FocusMemoryController.dpToPxInt(context, 10f)
                marginEnd = FocusMemoryController.dpToPxInt(context, 10f)
            }
            layoutParams = lp
        }
        row.addView(titleView)

        elapsedView = TextView(context).apply {
            maxLines = 1
            textSize = 12.5f
            fontFeatureSettings = "tnum"
            val lp = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = FocusMemoryController.dpToPxInt(context, 8f)
            }
            layoutParams = lp
        }
        row.addView(elapsedView)

        speedButton = TextView(context).apply {
            id = View.generateViewId()
            maxLines = 1
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            visibility = View.GONE
            contentDescription = "Cycle voice note playback speed"
            val hPad = FocusMemoryController.dpToPxInt(context, 8f)
            val vPad = FocusMemoryController.dpToPxInt(context, 3f)
            setPadding(hPad, vPad, hPad, vPad)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = FocusMemoryController.dpToPxInt(context, 8f)
            }
            setOnClickListener { onSpeedClick?.invoke() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        row.addView(speedButton)

        stopButton = ImageButton(context).apply {
            id = View.generateViewId()
            isFocusable = true
            isClickable = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(iconPad, iconPad, iconPad, iconPad)
            contentDescription = "Stop voice note"
            setOnClickListener { onStopClick?.invoke() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        row.addView(stopButton, LinearLayout.LayoutParams(btnSize, btnSize))

        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val progressHeight = FocusMemoryController.dpToPxInt(context, 2f).coerceAtLeast(2)
        progressTrack = View(context).apply {
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT,
                progressHeight,
                Gravity.BOTTOM
            )
        }
        addView(progressTrack)

        progressFill = View(context).apply {
            setBackgroundColor(Color.parseColor("#00A884"))
            layoutParams = LayoutParams(0, progressHeight, Gravity.BOTTOM or Gravity.START)
        }
        addView(progressFill)

        applyTheme(false)
    }

    fun show(
        title: String,
        elapsedText: String,
        progressFraction: Float,
        isPlaying: Boolean
    ) {
        titleView.text = title
        updateProgress(elapsedText, progressFraction, isPlaying)
        visibility = View.VISIBLE
    }

    fun updateProgress(
        elapsedText: String,
        progressFraction: Float,
        isPlaying: Boolean
    ) {
        elapsedView.text = elapsedText
        isCurrentlyPlaying = isPlaying
        currentProgress = progressFraction.coerceIn(0f, 1f)
        updatePlayPauseIcon()
        updateProgressWidth()
    }

    fun setSpeedLabel(label: String?) {
        if (label.isNullOrBlank()) {
            speedButton.visibility = View.GONE
        } else {
            speedButton.text = label
            speedButton.visibility = View.VISIBLE
        }
    }

    fun hide() {
        visibility = View.GONE
    }

    fun applyTheme(isLight: Boolean) {
        isLightTheme = isLight
        val bgColor = Color.parseColor(if (isLight) "#F0F2F5" else "#111B21")
        val textPrimary = Color.parseColor(if (isLight) "#111B21" else "#E9EDEF")
        val textSecondary = Color.parseColor(if (isLight) "#667781" else "#8696A0")
        val accent = Color.parseColor(if (isLight) "#008069" else "#00A884")
        val focusRing = Color.parseColor(if (isLight) "#008069" else "#25D366")
        val accentBg12 = Color.argb(0x1F, Color.red(accent), Color.green(accent), Color.blue(accent))
        val closeBg = if (isLight) Color.argb(0x14, 0, 0, 0) else Color.argb(0x18, 255, 255, 255)
        val trackColor = if (isLight) Color.argb(0x1F, 0, 0, 0) else Color.argb(0x26, 255, 255, 255)

        setBackgroundColor(bgColor)
        titleView.setTextColor(textPrimary)
        elapsedView.setTextColor(textSecondary)
        progressTrack.setBackgroundColor(trackColor)
        progressFill.setBackgroundColor(accent)

        seekBackButton.background = createCircleButtonBg(closeBg, focusRing)
        seekBackButton.setImageDrawable(
            FocusMemoryController.tintedIcon(context, R.drawable.ic_replay_10, textSecondary, 16f)
        )
        playPauseButton.background = createCircleButtonBg(accentBg12, focusRing)
        seekForwardButton.background = createCircleButtonBg(closeBg, focusRing)
        seekForwardButton.setImageDrawable(
            FocusMemoryController.tintedIcon(context, R.drawable.ic_forward_10, textSecondary, 16f)
        )
        speedButton.setTextColor(accent)
        speedButton.background = createPillButtonBg(accentBg12, focusRing)
        stopButton.background = createCircleButtonBg(closeBg, focusRing)
        stopButton.setImageDrawable(
            FocusMemoryController.tintedIcon(context, R.drawable.ic_close, textSecondary, 16f)
        )
        updatePlayPauseIcon()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateProgressWidth()
    }

    private fun updatePlayPauseIcon() {
        val accent = Color.parseColor(if (isLightTheme) "#008069" else "#00A884")
        val resId = if (isCurrentlyPlaying) R.drawable.ic_pause else R.drawable.ic_play
        playPauseButton.setImageDrawable(
            FocusMemoryController.tintedIcon(context, resId, accent, 16f)
        )
    }

    private fun updateProgressWidth() {
        val targetWidth = (width * currentProgress).toInt().coerceAtLeast(0)
        val lp = progressFill.layoutParams
        if (lp != null && lp.width != targetWidth) {
            lp.width = targetWidth
            progressFill.layoutParams = lp
        }
    }

    private fun createCircleButtonBg(fillColor: Int, focusStrokeColor: Int): StateListDrawable {
        val strokePx = FocusMemoryController.dpToPxInt(context, 2f)
        val insetPx = (strokePx / 2).coerceAtLeast(1)
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(strokePx, focusStrokeColor)
        }
        val normalLayer = LayerDrawable(arrayOf(normal)).apply {
            setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
        }
        val focusedLayer = LayerDrawable(arrayOf(focused)).apply {
            setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedLayer)
            addState(intArrayOf(), normalLayer)
        }
    }

    private fun createPillButtonBg(fillColor: Int, focusStrokeColor: Int): StateListDrawable {
        val radiusPx = FocusMemoryController.dpToPx(context, 12f)
        val strokePx = FocusMemoryController.dpToPxInt(context, 2f)
        val insetPx = (strokePx / 2).coerceAtLeast(1)
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke(strokePx, focusStrokeColor)
        }
        val normalLayer = LayerDrawable(arrayOf(normal)).apply {
            setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
        }
        val focusedLayer = LayerDrawable(arrayOf(focused)).apply {
            setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedLayer)
            addState(intArrayOf(), normalLayer)
        }
    }
}
