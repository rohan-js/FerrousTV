package dev.ferroustv.app.ui

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import dev.ferroustv.app.R
import java.io.File

/**
 * Remembers the last focused `(paneId, stableItemId)` across all TV panes and modals
 * and applies the canonical 10-foot D-Pad focus animation:
 * - scaleX / scaleY = 1.012f
 * - translationZ = 4dp
 * - emerald focus border alpha animation
 * - hardware layer promotion during the 110ms animation, restored to LAYER_TYPE_NONE on end/cancel.
 *
 * Also centralizes zapfast-inspired drawing helpers for message bubbles, pills,
 * inset focus rings, shape-changing toggle switches, tiled doodle wallpaper,
 * tinted vector icons, a memory-safe [BitmapLruCache], and themed 10-foot dialogs.
 */
class FocusMemoryController {

    enum class PaneId {
        NAV_RAIL,
        FILTER_CHIPS,
        CHAT_LIST,
        MESSAGE_TIMELINE,
        QUICK_REPLIES,
        COMPOSER,
        SETTINGS,
        MODAL,
        CALLS,
        UPDATES,
        ACTION_MENU,
        PIN_LOCK
    }

    data class FocusKey(val paneId: PaneId, val stableItemId: Long)

    private val lastFocusedByPane = mutableMapOf<PaneId, Long>()
    private var activePane: PaneId = PaneId.CHAT_LIST
    private var activeItemId: Long = View.NO_ID.toLong()

    fun rememberFocus(paneId: PaneId, stableItemId: Long) {
        if (stableItemId != View.NO_ID.toLong()) {
            lastFocusedByPane[paneId] = stableItemId
        }
        activePane = paneId
        activeItemId = stableItemId
    }

    /** Alias for [rememberFocus]. */
    fun remember(paneId: PaneId, stableItemId: Long) = rememberFocus(paneId, stableItemId)

    fun getLastItemId(paneId: PaneId): Long? = lastFocusedByPane[paneId]

    /** Alias for [getLastItemId]. */
    fun lastFocusedId(paneId: PaneId): Long? = getLastItemId(paneId)

    fun getActivePane(): PaneId = activePane

    fun getActiveItemId(): Long = activeItemId

    fun getActiveFocusKey(): FocusKey = FocusKey(activePane, activeItemId)

    fun clearPane(paneId: PaneId) {
        lastFocusedByPane.remove(paneId)
    }

    fun clearAll() {
        lastFocusedByPane.clear()
        activePane = PaneId.CHAT_LIST
        activeItemId = View.NO_ID.toLong()
    }

    /**
     * zapfast-style shape-changing pill switch (`44×24dp`).
     * - Off: outlined pill + smaller grey knob.
     * - On: filled `#00A884` pill + larger white knob with tinted `ic_check` inside.
     */
    class ToggleSwitchView(
        context: Context,
        initialChecked: Boolean,
        private var isLightTheme: Boolean,
        private val onToggle: (Boolean) -> Unit
    ) : FrameLayout(context) {

        var isChecked: Boolean = initialChecked
            private set

        private val trackDrawable = GradientDrawable()
        private val knobContainer = FrameLayout(context)
        private val knobDrawable = GradientDrawable()
        private val checkView = ImageView(context)

        private val trackWidthPx = dpToPxInt(context, 44f)
        private val trackHeightPx = dpToPxInt(context, 24f)
        private val offKnobSizePx = dpToPxInt(context, 14f)
        private val onKnobSizePx = dpToPxInt(context, 18f)
        private val offPaddingStartPx = dpToPxInt(context, 5f)
        private val onPaddingEndPx = dpToPxInt(context, 3f)
        private val accentColor = Color.parseColor("#00A884")
        private var animator: ValueAnimator? = null
        private var isFocusedState = false

        init {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(trackWidthPx, trackHeightPx)

            trackDrawable.shape = GradientDrawable.RECTANGLE
            trackDrawable.cornerRadius = trackHeightPx / 2f
            background = trackDrawable

            knobDrawable.shape = GradientDrawable.OVAL
            knobContainer.background = knobDrawable

            val checkSizePx = dpToPxInt(context, 12f)
            checkView.setImageDrawable(tintedIcon(context, R.drawable.ic_check, accentColor, 12f))
            checkView.scaleType = ImageView.ScaleType.FIT_CENTER
            knobContainer.addView(
                checkView,
                LayoutParams(checkSizePx, checkSizePx, Gravity.CENTER)
            )

            val initialSize = if (isChecked) onKnobSizePx else offKnobSizePx
            addView(
                knobContainer,
                LayoutParams(initialSize, initialSize, Gravity.START or Gravity.CENTER_VERTICAL)
            )

            renderState(if (isChecked) 1f else 0f)

            setOnClickListener { toggle() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_UP &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    toggle()
                    true
                } else {
                    false
                }
            }
            setOnFocusChangeListener { v, hasFocus ->
                isFocusedState = hasFocus
                applyFocusAnimation(v, hasFocus)
                renderState(if (isChecked) 1f else 0f)
            }
        }

        fun toggle() {
            setChecked(!isChecked, animate = true)
            onToggle(isChecked)
        }

        fun setChecked(checked: Boolean, animate: Boolean = false) {
            if (isChecked == checked && animate) return
            val from = if (isChecked) 1f else 0f
            isChecked = checked
            val to = if (checked) 1f else 0f
            animator?.cancel()
            if (animate) {
                animator = ValueAnimator.ofFloat(from, to).apply {
                    duration = 140L
                    interpolator = INTERPOLATOR
                    addUpdateListener { renderState(it.animatedValue as Float) }
                    start()
                }
            } else {
                renderState(to)
            }
        }

        fun applyTheme(isLight: Boolean) {
            isLightTheme = isLight
            renderState(if (isChecked) 1f else 0f)
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        private fun renderState(progress: Float) {
            val clamped = progress.coerceIn(0f, 1f)
            val offStroke = if (isLightTheme) Color.parseColor("#667781") else Color.parseColor("#8696A0")
            val focusStroke = if (isLightTheme) Color.parseColor("#008069") else Color.parseColor("#25D366")
            val offKnobColor = if (isLightTheme) Color.parseColor("#667781") else Color.parseColor("#8696A0")

            val fillAlpha = (clamped * 255).toInt()
            trackDrawable.setColor(
                Color.argb(fillAlpha, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
            )

            val strokeColor = when {
                isFocusedState -> focusStroke
                clamped > 0.5f -> accentColor
                else -> offStroke
            }
            val strokeWidth = if (isFocusedState) {
                dpToPxInt(context, 2f)
            } else {
                dpToPxInt(context, 1.5f)
            }
            trackDrawable.setStroke(strokeWidth, strokeColor)

            val knobSize = (offKnobSizePx + (onKnobSizePx - offKnobSizePx) * clamped).toInt()
            val startX = offPaddingStartPx.toFloat()
            val endX = (trackWidthPx - onPaddingEndPx - onKnobSizePx).toFloat()
            val tx = startX + (endX - startX) * clamped

            val lp = knobContainer.layoutParams as LayoutParams
            if (lp.width != knobSize || lp.height != knobSize) {
                lp.width = knobSize
                lp.height = knobSize
                knobContainer.layoutParams = lp
            }
            knobContainer.translationX = tx

            val knobColor = blendColor(offKnobColor, Color.WHITE, clamped)
            knobDrawable.setColor(knobColor)

            checkView.alpha = ((clamped - 0.35f) / 0.65f).coerceIn(0f, 1f)
            checkView.scaleX = 0.7f + 0.3f * clamped
            checkView.scaleY = 0.7f + 0.3f * clamped
        }
    }

    companion object {
        const val FOCUS_SCALE = 1.012f
        const val FOCUS_DURATION_MS = 110L
        const val FOCUS_ELEVATION_DP = 4f

        private const val ACCENT_DARK_HEX = "#00A884"
        private const val ACCENT_FOCUS_DARK_HEX = "#25D366"
        private const val ACCENT_LIGHT_HEX = "#008069"
        private const val WALLPAPER_DARK_HEX = "#0B141A"
        private const val WALLPAPER_LIGHT_HEX = "#EFEAE2"
        private const val DOODLE_TILE_PX = 160
        private const val BITMAP_CACHE_MAX_BYTES = 2560 * 1024 // ~2.5 MB cap

        private val INTERPOLATOR = DecelerateInterpolator()

        @Volatile
        private var cachedDoodleDark: Bitmap? = null
        @Volatile
        private var cachedDoodleLight: Bitmap? = null

        /**
         * Memory-safe LRU bitmap cache (~2.5 MB) for avatars and thumbnails.
         * Uses [Bitmap.Config.RGB_565] decoding with `inSampleSize` so bitmaps stay tiny
         * on 991 MB MiTV4I devices. [trim] evicts entries WITHOUT recycling live displayed bitmaps.
         */
        class BitmapLruCache(maxBytes: Int = BITMAP_CACHE_MAX_BYTES) {
            private val cache = object : LruCache<String, Bitmap>(maxBytes) {
                override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
            }

            fun get(key: String): Bitmap? = cache.get(key)?.takeUnless { it.isRecycled }

            fun put(key: String, bitmap: Bitmap) {
                if (!bitmap.isRecycled) {
                    cache.put(key, bitmap)
                }
            }

            fun remove(key: String) {
                cache.remove(key)
            }

            /** Evicts cached references safely without recycling bitmaps that may still be drawn. */
            fun trim() {
                cache.evictAll()
            }

            fun decodeBytes(
                bytes: ByteArray,
                maxWidthPx: Int = 256,
                maxHeightPx: Int = 256
            ): Bitmap? = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inSampleSize = calculateInSampleSize(bounds, maxWidthPx, maxHeightPx)
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }.getOrNull()

            fun decodeFile(
                path: String,
                maxWidthPx: Int = 192,
                maxHeightPx: Int = 192
            ): Bitmap? = runCatching {
                val file = File(path)
                if (!file.exists()) return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inSampleSize = calculateInSampleSize(bounds, maxWidthPx, maxHeightPx)
                }
                BitmapFactory.decodeFile(path, opts)
            }.getOrNull()

            private fun calculateInSampleSize(
                options: BitmapFactory.Options,
                reqWidth: Int,
                reqHeight: Int
            ): Int {
                val height = options.outHeight
                val width = options.outWidth
                var inSampleSize = 1
                if (height > reqHeight || width > reqWidth) {
                    val halfHeight = height / 2
                    val halfWidth = width / 2
                    while ((halfHeight / inSampleSize) >= reqHeight &&
                        (halfWidth / inSampleSize) >= reqWidth
                    ) {
                        inSampleSize *= 2
                    }
                }
                return inSampleSize.coerceAtLeast(1)
            }
        }

        val bitmapCache: BitmapLruCache = BitmapLruCache()

        /**
         * Drops cached doodle wallpaper tiles and evicts [bitmapCache] under memory pressure.
         *
         * Never recycles bitmaps here: drawables holding references stay attached to live
         * views until rebound/GC'd, and recycling causes native "freed bitmap" aborts on MiTV4I.
         */
        @JvmStatic
        @Synchronized
        fun trimMemory() {
            cachedDoodleDark = null
            cachedDoodleLight = null
            bitmapCache.trim()
        }

        /**
         * Applies the FerrousTV D-Pad focus animation using ViewPropertyAnimator with
         * temporary hardware layer promotion and clean restoration to LAYER_TYPE_NONE.
         */
        @JvmStatic
        fun applyFocusAnimation(
            view: View,
            focused: Boolean,
            borderDrawable: GradientDrawable? = null,
            accentColor: Int? = null
        ) {
            view.animate().cancel()
            val targetScale = if (focused) FOCUS_SCALE else 1.0f
            val targetZ = if (focused) dpToPx(view.context, FOCUS_ELEVATION_DP) else 0f

            // Apply emerald border alpha if a GradientDrawable border was supplied.
            if (borderDrawable != null) {
                val color = accentColor ?: ContextCompat.getColor(view.context, R.color.ferrous_accent)
                val strokeWidth = if (focused) dpToPx(view.context, 2.5f).toInt() else 0
                val alphaColor = if (focused) {
                    color
                } else {
                    Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))
                }
                borderDrawable.setStroke(strokeWidth, alphaColor)
            }

            // Use hardware layer only during the transition to avoid lingering GPU memory overhead.
            view.animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .translationZ(targetZ)
                .setDuration(FOCUS_DURATION_MS)
                .setInterpolator(INTERPOLATOR)
                .withLayer()
                .withEndAction {
                    view.setLayerType(View.LAYER_TYPE_NONE, null)
                }
                .start()
        }

        /**
         * Creates a reusable rounded rectangle background with an emerald focus border slot.
         */
        @JvmStatic
        fun createFocusableBackground(
            context: Context,
            fillColor: Int,
            cornerRadiusDp: Float = 12f
        ): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(context, cornerRadiusDp)
                setColor(fillColor)
                setStroke(0, Color.TRANSPARENT)
            }
        }

        /**
         * Shared inset focus-ring [StateListDrawable] helper for cards, rows, and dialog buttons.
         */
        @JvmStatic
        fun createInsetFocusDrawable(
            context: Context,
            fillColor: Int,
            strokeColor: Int = Color.TRANSPARENT,
            cornerRadiusDp: Float = 12f,
            focusStrokeColor: Int = Color.parseColor(ACCENT_DARK_HEX),
            strokeWidthDp: Float = 1f,
            focusStrokeWidthDp: Float = 2f
        ): StateListDrawable {
            val radiusPx = dpToPx(context, cornerRadiusDp)
            val normalStrokePx = if (strokeColor == Color.TRANSPARENT) 0 else dpToPxInt(context, strokeWidthDp)
            val focusStrokePx = dpToPxInt(context, focusStrokeWidthDp)

            val normalShape = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(fillColor)
                setStroke(normalStrokePx, strokeColor)
            }
            val normalDrawable: Drawable = if (normalStrokePx > 0) {
                val normalInset = (normalStrokePx / 2).coerceAtLeast(1)
                LayerDrawable(arrayOf<Drawable>(normalShape)).apply {
                    setLayerInset(0, normalInset, normalInset, normalInset, normalInset)
                }
            } else {
                normalShape
            }

            val focusedShape = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(fillColor)
                setStroke(focusStrokePx, focusStrokeColor)
            }
            val focusInset = (focusStrokePx / 2).coerceAtLeast(1)
            val focusedDrawable = LayerDrawable(arrayOf<Drawable>(focusedShape)).apply {
                setLayerInset(0, focusInset, focusInset, focusInset, focusInset)
            }

            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focusedDrawable)
                addState(intArrayOf(android.R.attr.state_selected), focusedDrawable)
                addState(intArrayOf(), normalDrawable)
            }
        }

        /**
         * Applies a uniform D-pad focus ring and [applyFocusAnimation] to any view.
         */
        @JvmStatic
        fun applyUniformFocusRing(
            view: View,
            fillColor: Int,
            isLight: Boolean,
            cornerRadiusDp: Float = 12f,
            strokeColor: Int = Color.TRANSPARENT,
            onFocusChanged: ((Boolean) -> Unit)? = null
        ) {
            val focusColor = Color.parseColor(if (isLight) ACCENT_LIGHT_HEX else ACCENT_FOCUS_DARK_HEX)
            view.isFocusable = true
            view.isFocusableInTouchMode = false
            view.background = createInsetFocusDrawable(
                context = view.context,
                fillColor = fillColor,
                strokeColor = strokeColor,
                cornerRadiusDp = cornerRadiusDp,
                focusStrokeColor = focusColor
            )
            view.setOnFocusChangeListener { v, hasFocus ->
                applyFocusAnimation(v, hasFocus, accentColor = focusColor)
                onFocusChanged?.invoke(hasFocus)
            }
        }

        /**
         * Reusable themed 10-foot confirmation dialog replacing system `AlertDialog.Builder`.
         */
        @JvmStatic
        fun showConfirmDialog(
            context: Context,
            title: String,
            message: String,
            confirmLabel: String = "Confirm",
            cancelLabel: String = "Cancel",
            isLightTheme: Boolean = false,
            isDestructive: Boolean = false,
            onConfirm: () -> Unit
        ): Dialog {
            val dialog = Dialog(context)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

            val surfaceColor = if (isLightTheme) Color.WHITE else Color.parseColor("#202C33")
            val borderColor = if (isLightTheme) Color.parseColor("#D1D7DB") else Color.parseColor("#2A3942")
            val primaryText = if (isLightTheme) Color.parseColor("#111B21") else Color.parseColor("#E9EDEF")
            val secondaryText = if (isLightTheme) Color.parseColor("#515F67") else Color.parseColor("#97A5AE")
            val accent = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_DARK_HEX)
            val focusRing = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_FOCUS_DARK_HEX)
            val dangerColor = Color.parseColor(if (isLightTheme) "#EA0038" else "#EA4335")
            val confirmFill = if (isDestructive) dangerColor else accent
            val confirmTextColor = if (isDestructive || isLightTheme) Color.WHITE else Color.parseColor("#0B141A")
            val cancelFill = if (isLightTheme) Color.parseColor("#F0F2F5") else Color.parseColor("#2A3942")

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                minimumWidth = dpToPxInt(context, 400f)
                val pad = dpToPxInt(context, 24f)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(context, 18f)
                    setColor(surfaceColor)
                    setStroke(dpToPxInt(context, 1f), borderColor)
                }
            }
            root.addView(TextView(context).apply {
                text = title
                textSize = 19f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 10f) }
            })
            root.addView(TextView(context).apply {
                text = message
                textSize = 14f
                setTextColor(secondaryText)
                setLineSpacing(dpToPx(context, 2f), 1f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 20f) }
            })

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                clipChildren = false
                clipToPadding = false
            }
            val cancelBtn = TextView(context).apply {
                text = cancelLabel
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(dpToPxInt(context, 20f), dpToPxInt(context, 10f), dpToPxInt(context, 20f), dpToPxInt(context, 10f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dpToPxInt(context, 10f) }
                setOnClickListener { dialog.dismiss() }
            }
            applyUniformFocusRing(cancelBtn, cancelFill, isLightTheme, 12f, borderColor)

            val confirmBtn = TextView(context).apply {
                text = confirmLabel
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(confirmTextColor)
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(dpToPxInt(context, 22f), dpToPxInt(context, 10f), dpToPxInt(context, 22f), dpToPxInt(context, 10f))
                setOnClickListener {
                    dialog.dismiss()
                    onConfirm()
                }
            }
            confirmBtn.isFocusable = true
            confirmBtn.isFocusableInTouchMode = false
            confirmBtn.background = createInsetFocusDrawable(
                context,
                confirmFill,
                Color.TRANSPARENT,
                12f,
                if (isDestructive) primaryText else focusRing
            )
            confirmBtn.setOnFocusChangeListener { v, hasFocus ->
                applyFocusAnimation(v, hasFocus, accentColor = focusRing)
            }

            btnRow.addView(cancelBtn)
            btnRow.addView(confirmBtn)
            root.addView(btnRow)

            dialog.setContentView(root)
            dialog.setOnShowListener { confirmBtn.requestFocus() }
            dialog.show()
            return dialog
        }

        /**
         * Reusable themed 10-foot single-line input dialog replacing system `AlertDialog.Builder`.
         */
        @JvmStatic
        fun showInputDialog(
            context: Context,
            title: String,
            hint: String = "",
            initialValue: String = "",
            confirmLabel: String = "Save",
            cancelLabel: String = "Cancel",
            isLightTheme: Boolean = false,
            onSubmit: (String) -> Unit
        ): Dialog {
            val dialog = Dialog(context)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

            val surfaceColor = if (isLightTheme) Color.WHITE else Color.parseColor("#202C33")
            val inputBg = if (isLightTheme) Color.parseColor("#F0F2F5") else Color.parseColor("#2A3942")
            val borderColor = if (isLightTheme) Color.parseColor("#D1D7DB") else Color.parseColor("#2A3942")
            val primaryText = if (isLightTheme) Color.parseColor("#111B21") else Color.parseColor("#E9EDEF")
            val secondaryText = if (isLightTheme) Color.parseColor("#515F67") else Color.parseColor("#97A5AE")
            val accent = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_DARK_HEX)
            val focusRing = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_FOCUS_DARK_HEX)
            val onAccent = if (isLightTheme) Color.WHITE else Color.parseColor("#0B141A")

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                minimumWidth = dpToPxInt(context, 420f)
                val pad = dpToPxInt(context, 24f)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(context, 18f)
                    setColor(surfaceColor)
                    setStroke(dpToPxInt(context, 1f), borderColor)
                }
            }
            root.addView(TextView(context).apply {
                text = title
                textSize = 19f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 12f) }
            })
            val input = EditText(context).apply {
                setText(initialValue)
                setSelection(initialValue.length)
                setTextColor(primaryText)
                setHintTextColor(secondaryText)
                textSize = 15f
                isSingleLine = true
                setPadding(dpToPxInt(context, 14f), dpToPxInt(context, 10f), dpToPxInt(context, 14f), dpToPxInt(context, 10f))
                background = createInsetFocusDrawable(context, inputBg, borderColor, 10f, focusRing)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 18f) }
            }
            input.hint = hint
            root.addView(input)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                clipChildren = false
                clipToPadding = false
            }
            val cancelBtn = TextView(context).apply {
                text = cancelLabel
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                isClickable = true
                setPadding(dpToPxInt(context, 20f), dpToPxInt(context, 10f), dpToPxInt(context, 20f), dpToPxInt(context, 10f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dpToPxInt(context, 10f) }
                setOnClickListener { dialog.dismiss() }
            }
            applyUniformFocusRing(cancelBtn, inputBg, isLightTheme, 12f, borderColor)

            val confirmBtn = TextView(context).apply {
                text = confirmLabel
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(onAccent)
                isClickable = true
                setPadding(dpToPxInt(context, 22f), dpToPxInt(context, 10f), dpToPxInt(context, 22f), dpToPxInt(context, 10f))
                setOnClickListener {
                    val value = input.text?.toString()?.trim().orEmpty()
                    dialog.dismiss()
                    onSubmit(value)
                }
            }
            applyUniformFocusRing(confirmBtn, accent, isLightTheme, 12f)

            btnRow.addView(cancelBtn)
            btnRow.addView(confirmBtn)
            root.addView(btnRow)

            dialog.setContentView(root)
            dialog.setOnShowListener { input.requestFocus() }
            dialog.show()
            return dialog
        }

        /**
         * Reusable themed 10-foot multi-line editor dialog (e.g., quick replies editor).
         */
        @JvmStatic
        fun showMultiLineEditorDialog(
            context: Context,
            title: String,
            subtitle: String,
            initialText: String,
            hintText: String = "",
            confirmLabel: String = "Save",
            cancelLabel: String = "Cancel",
            isLightTheme: Boolean = false,
            onSubmit: (String) -> Unit
        ): Dialog {
            val dialog = Dialog(context)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

            val surfaceColor = if (isLightTheme) Color.WHITE else Color.parseColor("#202C33")
            val inputBg = if (isLightTheme) Color.parseColor("#F0F2F5") else Color.parseColor("#2A3942")
            val borderColor = if (isLightTheme) Color.parseColor("#D1D7DB") else Color.parseColor("#2A3942")
            val primaryText = if (isLightTheme) Color.parseColor("#111B21") else Color.parseColor("#E9EDEF")
            val secondaryText = if (isLightTheme) Color.parseColor("#515F67") else Color.parseColor("#97A5AE")
            val accent = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_DARK_HEX)
            val focusRing = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_FOCUS_DARK_HEX)
            val onAccent = if (isLightTheme) Color.WHITE else Color.parseColor("#0B141A")

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                minimumWidth = dpToPxInt(context, 440f)
                val pad = dpToPxInt(context, 24f)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(context, 18f)
                    setColor(surfaceColor)
                    setStroke(dpToPxInt(context, 1f), borderColor)
                }
            }
            root.addView(TextView(context).apply {
                text = title
                textSize = 19f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 6f) }
            })
            if (subtitle.isNotBlank()) {
                root.addView(TextView(context).apply {
                    text = subtitle
                    textSize = 13f
                    setTextColor(secondaryText)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dpToPxInt(context, 10f) }
                })
            }
            val input = EditText(context).apply {
                setText(initialText)
                setTextColor(primaryText)
                setHintTextColor(secondaryText)
                minLines = 5
                maxLines = 8
                textSize = 14.5f
                gravity = Gravity.TOP or Gravity.START
                setPadding(dpToPxInt(context, 12f), dpToPxInt(context, 10f), dpToPxInt(context, 12f), dpToPxInt(context, 10f))
                background = createInsetFocusDrawable(context, inputBg, borderColor, 10f, focusRing)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 16f) }
            }
            input.hint = hintText
            root.addView(input)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                clipChildren = false
                clipToPadding = false
            }
            val cancelBtn = TextView(context).apply {
                text = cancelLabel
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                isClickable = true
                setPadding(dpToPxInt(context, 20f), dpToPxInt(context, 10f), dpToPxInt(context, 20f), dpToPxInt(context, 10f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dpToPxInt(context, 10f) }
                setOnClickListener { dialog.dismiss() }
            }
            applyUniformFocusRing(cancelBtn, inputBg, isLightTheme, 12f, borderColor)

            val saveBtn = TextView(context).apply {
                text = confirmLabel
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(onAccent)
                isClickable = true
                setPadding(dpToPxInt(context, 22f), dpToPxInt(context, 10f), dpToPxInt(context, 22f), dpToPxInt(context, 10f))
                setOnClickListener {
                    val value = input.text?.toString().orEmpty()
                    dialog.dismiss()
                    onSubmit(value)
                }
            }
            applyUniformFocusRing(saveBtn, accent, isLightTheme, 12f)

            btnRow.addView(cancelBtn)
            btnRow.addView(saveBtn)
            root.addView(btnRow)

            dialog.setContentView(root)
            dialog.setOnShowListener { input.requestFocus() }
            dialog.show()
            return dialog
        }

        /**
         * Reusable themed 10-foot choice/menu dialog replacing `AlertDialog.Builder.setItems` /
         * `setSingleChoiceItems`.
         */
        @JvmStatic
        fun showChoiceDialog(
            context: Context,
            title: String,
            items: List<String>,
            selectedIndex: Int = -1,
            isLightTheme: Boolean = false,
            onSelected: (Int) -> Unit
        ): Dialog {
            val dialog = Dialog(context)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

            val surfaceColor = if (isLightTheme) Color.WHITE else Color.parseColor("#202C33")
            val rowFill = if (isLightTheme) Color.parseColor("#F0F2F5") else Color.parseColor("#111B21")
            val activeFill = if (isLightTheme) Color.parseColor("#E3F5EE") else Color.parseColor("#2A3942")
            val borderColor = if (isLightTheme) Color.parseColor("#D1D7DB") else Color.parseColor("#2A3942")
            val primaryText = if (isLightTheme) Color.parseColor("#111B21") else Color.parseColor("#E9EDEF")
            val accent = Color.parseColor(if (isLightTheme) ACCENT_LIGHT_HEX else ACCENT_DARK_HEX)

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                minimumWidth = dpToPxInt(context, 400f)
                val pad = dpToPxInt(context, 22f)
                setPadding(pad, pad, pad, pad)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(context, 18f)
                    setColor(surfaceColor)
                    setStroke(dpToPxInt(context, 1f), borderColor)
                }
            }
            root.addView(TextView(context).apply {
                text = title
                textSize = 18f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPxInt(context, 12f) }
            })

            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                clipChildren = true
                clipToPadding = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val listCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setPadding(dpToPxInt(context, 2f), dpToPxInt(context, 2f), dpToPxInt(context, 2f), dpToPxInt(context, 2f))
            }
            var initialFocus: View? = null
            items.forEachIndexed { idx, label ->
                val isSelected = idx == selectedIndex
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setPadding(dpToPxInt(context, 16f), dpToPxInt(context, 12f), dpToPxInt(context, 16f), dpToPxInt(context, 12f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dpToPxInt(context, 6f) }
                    addView(TextView(context).apply {
                        text = label
                        textSize = 14.5f
                        setTypeface(typeface, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(if (isSelected) accent else primaryText)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    if (isSelected) {
                        addView(ImageView(context).apply {
                            setImageDrawable(tintedIcon(context, R.drawable.ic_check, accent, 18f))
                            layoutParams = LinearLayout.LayoutParams(dpToPxInt(context, 18f), dpToPxInt(context, 18f))
                        })
                    }
                    setOnClickListener {
                        dialog.dismiss()
                        onSelected(idx)
                    }
                }
                applyUniformFocusRing(row, if (isSelected) activeFill else rowFill, isLightTheme, 10f, borderColor)
                if (isSelected || initialFocus == null) initialFocus = row
                listCol.addView(row)
            }
            scroll.addView(listCol)
            root.addView(scroll)

            dialog.setContentView(root)
            dialog.setOnShowListener { initialFocus?.requestFocus() }
            dialog.show()
            return dialog
        }

        /**
         * Creates a zapfast-style asymmetric message bubble background with:
         * - 12dp radii (3dp squared top-left for incoming first-in-run, top-right for outgoing first-in-run)
         * - subtle 1dp raised top edge highlight via LayerDrawable top inset
         * - single centralized 2dp D-Pad focus ring (#25D366 dark / #008069 light)
         */
        @JvmStatic
        fun createBubbleBackground(
            ctx: Context,
            fillColor: Int,
            isOutgoing: Boolean,
            isFirstInRun: Boolean,
            isLight: Boolean
        ): StateListDrawable {
            val r = dpToPx(ctx, 12f)
            val tailR = dpToPx(ctx, 3f)
            val radii = when {
                isFirstInRun && !isOutgoing -> floatArrayOf(tailR, tailR, r, r, r, r, r, r)
                isFirstInRun && isOutgoing -> floatArrayOf(r, r, tailR, tailR, r, r, r, r)
                else -> floatArrayOf(r, r, r, r, r, r, r, r)
            }

            val topHighlightColor = if (isLight) {
                Color.argb(0x88, 255, 255, 255)
            } else {
                Color.argb(0x1C, 255, 255, 255)
            }
            val focusStrokeColor = if (isLight) {
                Color.parseColor(ACCENT_LIGHT_HEX)
            } else {
                Color.parseColor(ACCENT_FOCUS_DARK_HEX)
            }
            val highlightPx = dpToPxInt(ctx, 1f).coerceAtLeast(1)
            val focusStrokePx = dpToPxInt(ctx, 2f)

            fun buildStateDrawable(focused: Boolean): LayerDrawable {
                val highlightLayer = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii = radii
                    setColor(topHighlightColor)
                }
                val bodyLayer = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii = radii
                    setColor(fillColor)
                }
                val layers = if (focused) {
                    val ringLayer = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadii = radii
                        setColor(Color.TRANSPARENT)
                        setStroke(focusStrokePx, focusStrokeColor)
                    }
                    arrayOf<Drawable>(highlightLayer, bodyLayer, ringLayer)
                } else {
                    arrayOf<Drawable>(highlightLayer, bodyLayer)
                }
                return LayerDrawable(layers).apply {
                    setLayerInset(1, 0, highlightPx, 0, 0)
                    if (focused) {
                        val ringInset = (focusStrokePx / 2).coerceAtLeast(1)
                        setLayerInset(2, ringInset, ringInset, ringInset, ringInset)
                    }
                }
            }

            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), buildStateDrawable(true))
                addState(intArrayOf(android.R.attr.state_selected), buildStateDrawable(true))
                addState(intArrayOf(), buildStateDrawable(false))
            }
        }

        /**
         * Creates a pill-shaped [StateListDrawable] for search bars, filter chips,
         * call buttons, composer input, and quick replies.
         */
        @JvmStatic
        fun createPillBackground(
            ctx: Context,
            fillColor: Int,
            strokeColor: Int = Color.TRANSPARENT,
            strokeWidthDp: Float = 1f,
            focusedStrokeColor: Int = Color.parseColor(ACCENT_DARK_HEX)
        ): StateListDrawable {
            val radiusPx = dpToPx(ctx, 999f)
            val normalStrokePx = if (strokeColor == Color.TRANSPARENT) 0 else dpToPxInt(ctx, strokeWidthDp)
            val focusStrokePx = dpToPxInt(ctx, 2f)

            val normal = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(fillColor)
                setStroke(normalStrokePx, strokeColor)
            }
            val focused = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusPx
                setColor(fillColor)
                setStroke(focusStrokePx, focusedStrokeColor)
            }
            val insetPx = (focusStrokePx / 2).coerceAtLeast(1)
            val focusedInset = LayerDrawable(arrayOf<Drawable>(focused)).apply {
                setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focusedInset)
                addState(intArrayOf(android.R.attr.state_selected), focusedInset)
                addState(intArrayOf(), normal)
            }
        }

        /**
         * Creates a zapfast shape-changing pill switch (`44×24dp`).
         */
        @JvmStatic
        fun createToggleSwitchView(
            ctx: Context,
            checked: Boolean,
            isLight: Boolean,
            onToggle: (Boolean) -> Unit
        ): ToggleSwitchView {
            return ToggleSwitchView(ctx, checked, isLight, onToggle)
        }

        /**
         * Renders `R.drawable.wa_doodle_tile` into a single small `160×160` ARGB_8888 bitmap
         * (~100 KB total RAM) wrapped in a repeating [BitmapDrawable] over the wallpaper base color.
         */
        @JvmStatic
        fun createDoodleBackground(ctx: Context, isLight: Boolean): Drawable {
            val baseColor = Color.parseColor(if (isLight) WALLPAPER_LIGHT_HEX else WALLPAPER_DARK_HEX)
            val baseDrawable = ColorDrawable(baseColor)

            val bitmap = getOrCreateDoodleTile(ctx, isLight) ?: return baseDrawable

            val tileDrawable = BitmapDrawable(ctx.resources, bitmap).apply {
                setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                isFilterBitmap = true
            }

            return LayerDrawable(arrayOf<Drawable>(baseDrawable, tileDrawable))
        }

        @Synchronized
        private fun getOrCreateDoodleTile(ctx: Context, isLight: Boolean): Bitmap? {
            val existing = if (isLight) cachedDoodleLight else cachedDoodleDark
            if (existing != null && !existing.isRecycled) {
                return existing
            }
            val source = ContextCompat.getDrawable(ctx, R.drawable.wa_doodle_tile)?.mutate()
                ?: return null

            val tintColor = if (isLight) {
                // #667781 at ~6% alpha
                Color.argb(15, 0x66, 0x77, 0x81)
            } else {
                // white at ~4% alpha
                Color.argb(10, 255, 255, 255)
            }

            val bitmap = Bitmap.createBitmap(
                DOODLE_TILE_PX,
                DOODLE_TILE_PX,
                Bitmap.Config.ARGB_8888
            )
            val canvas = Canvas(bitmap)
            source.setBounds(0, 0, DOODLE_TILE_PX, DOODLE_TILE_PX)
            DrawableCompat.setTintMode(source, PorterDuff.Mode.SRC_IN)
            DrawableCompat.setTint(source, tintColor)
            source.draw(canvas)

            if (isLight) {
                cachedDoodleLight = bitmap
            } else {
                cachedDoodleDark = bitmap
            }
            return bitmap
        }

        /**
         * Returns a crisp sized and tinted vector [Drawable] helper (never uses emojis).
         */
        @JvmStatic
        fun tintedIcon(
            ctx: Context,
            drawableRes: Int,
            color: Int,
            sizeDp: Float = 24f
        ): Drawable {
            val sizePx = dpToPxInt(ctx, sizeDp).coerceAtLeast(1)
            val drawable = ContextCompat.getDrawable(ctx, drawableRes)?.mutate()
                ?: return ColorDrawable(Color.TRANSPARENT).apply { setBounds(0, 0, sizePx, sizePx) }
            DrawableCompat.setTintMode(drawable, PorterDuff.Mode.SRC_IN)
            DrawableCompat.setTint(drawable, color)
            drawable.setBounds(0, 0, sizePx, sizePx)
            return drawable
        }

        @JvmStatic
        fun dpToPx(context: Context, dp: Float): Float {
            return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                dp,
                context.resources.displayMetrics
            )
        }

        @JvmStatic
        fun dpToPxInt(context: Context, dp: Float): Int {
            return dpToPx(context, dp).toInt()
        }

        private fun blendColor(from: Int, to: Int, fraction: Float): Int {
            val inv = 1f - fraction
            val a = (Color.alpha(from) * inv + Color.alpha(to) * fraction).toInt()
            val r = (Color.red(from) * inv + Color.red(to) * fraction).toInt()
            val g = (Color.green(from) * inv + Color.green(to) * fraction).toInt()
            val b = (Color.blue(from) * inv + Color.blue(to) * fraction).toInt()
            return Color.argb(a, r, g, b)
        }
    }
}
