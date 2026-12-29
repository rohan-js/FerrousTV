package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.ferroustv.app.R

/**
 * Built-in D-Pad-navigable keyboard (Google Stitch Screen 9 × zapfast) with:
 * - WhatsApp dark/light rounded keycaps (`#2A3942` dark / `#FFFFFF` light)
 * - Mode switch pills (`ABC` / `123` / `Emoji`)
 * - Crisp `ic_backspace` and `ic_send` vector keys
 * - Bright emerald `Send` key
 * - Strict horizontal row wrap-around so LEFT/RIGHT never loses focus to the chat list.
 */
class DpadKeyboardView @JvmOverloads constructor(
    context: Context,
    private val onKeyInput: (String) -> Unit = {},
    private val onBackspace: () -> Unit = {},
    private val onSend: () -> Unit = {},
    private val onOpenEmoji: () -> Unit = {},
    private val onDismiss: () -> Unit = {}
) : LinearLayout(context) {

    enum class Mode { ABC, NUM_SYM, ACCENTS }

    private var mode: Mode = Mode.ABC
    private var uppercase: Boolean = false
    private var isLightTheme: Boolean = false
    private val rowViews = mutableListOf<List<View>>()

    init {
        orientation = VERTICAL
        setPadding(dp(14f), dp(10f), dp(14f), dp(12f))
        clipChildren = false
        clipToPadding = false
        applyChrome()
        rebuildKeys()
    }

    fun applyTheme(isLight: Boolean) {
        if (isLightTheme != isLight) {
            isLightTheme = isLight
            applyChrome()
            rebuildKeys()
        }
    }

    fun setMode(newMode: Mode) {
        mode = newMode
        rebuildKeys()
    }

    fun focusFirstKey() {
        rowViews.firstOrNull()?.firstOrNull()?.post {
            rowViews.firstOrNull()?.firstOrNull()?.requestFocus()
        }
    }

    private fun applyChrome() {
        val surface = if (isLightTheme) COLOR_TRAY_LIGHT else COLOR_TRAY_DARK
        val border = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val r = dp(16f).toFloat()
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(surface)
            setStroke(dp(1f), border)
        }
        elevation = dp(10f).toFloat()
    }

    private fun rebuildKeys() {
        val hadFocus = hasFocus()
        var focusedRow = -1
        var focusedCol = -1
        var focusedToken: String? = null
        if (hadFocus) {
            outer@ for (r in rowViews.indices) {
                val cols = rowViews[r]
                for (c in cols.indices) {
                    if (cols[c].hasFocus()) {
                        focusedRow = r
                        focusedCol = c
                        focusedToken = cols[c].tag as? String
                        break@outer
                    }
                }
            }
        }
        removeAllViews()
        rowViews.clear()

        val rows: List<List<String>> = when (mode) {
            Mode.ABC -> listOf(
                listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
                listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", "BACKSPACE"),
                listOf("123", "áé", "Emoji", "SPACE", "SEND", "CLOSE")
            )
            Mode.NUM_SYM -> listOf(
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                listOf("-", "/", ":", ";", "(", ")", "$", "&", "@", "\""),
                listOf(".", ",", "?", "!", "'", "+", "=", "_", "BACKSPACE"),
                listOf("ABC", "áé", "Emoji", "SPACE", "SEND", "CLOSE")
            )
            Mode.ACCENTS -> listOf(
                listOf("á", "à", "â", "ä", "ã", "é", "è", "ê", "ë"),
                listOf("í", "ì", "î", "ï", "ó", "ò", "ô", "ö", "ñ"),
                listOf("ú", "ù", "û", "ü", "ç", "¿", "¡", "€", "BACKSPACE"),
                listOf("ABC", "123", "Emoji", "SPACE", "SEND", "CLOSE")
            )
        }

        rows.forEachIndexed { rIdx, keys ->
            val rowLayout = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
                clipToPadding = false
                setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = if (rIdx < rows.lastIndex) dp(6f) else 0
                }
            }
            val currentRowButtons = mutableListOf<View>()
            keys.forEachIndexed { cIdx, rawKey ->
                val weight = when (rawKey) {
                    "SPACE" -> 2.8f
                    "SEND" -> 1.6f
                    "CLOSE" -> 1.0f
                    "123", "ABC", "áé", "Emoji" -> 1.15f
                    else -> 1.0f
                }
                val btn = createKeyButton(rawKey, rIdx, cIdx, keys.size, weight)
                rowLayout.addView(btn)
                currentRowButtons.add(btn)
            }
            rowViews.add(currentRowButtons)
            addView(rowLayout)
        }

        if (hadFocus && rowViews.isNotEmpty()) {
            var target: View? = null
            if (focusedToken != null) {
                outer@ for (r in rowViews) {
                    for (v in r) {
                        if (v.tag == focusedToken) {
                            target = v
                            break@outer
                        }
                    }
                }
            }
            if (target == null && focusedRow >= 0 && focusedCol >= 0) {
                val r = rowViews.getOrNull(focusedRow.coerceIn(0, rowViews.lastIndex))
                target = r?.getOrNull(focusedCol.coerceIn(0, (r.size - 1).coerceAtLeast(0)))
            }
            target?.post { target.requestFocus() }
        }
    }

    private fun createKeyButton(
        token: String,
        row: Int,
        col: Int,
        rowSize: Int,
        weight: Float
    ): View {
        val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val focusRing = if (isLightTheme) COLOR_FOCUS_RING_LIGHT else COLOR_FOCUS_RING_DARK
        val onAccent = if (isLightTheme) Color.WHITE else Color.parseColor("#0B141A")
        val keycapColor = if (isLightTheme) COLOR_KEY_LIGHT else COLOR_KEY_DARK
        val pillColor = if (isLightTheme) COLOR_PILL_LIGHT else COLOR_PILL_DARK
        val borderColor = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK

        val isSend = token == "SEND"
        val isModePill = token in setOf("ABC", "123", "áé", "Emoji", "SHIFT")
        val isIconOnly = token == "BACKSPACE" || token == "CLOSE"

        val baseColor = when {
            isSend -> accent
            isModePill -> if (token == "SHIFT" && uppercase) accent else pillColor
            else -> keycapColor
        }
        val textColor = when {
            isSend -> onAccent
            token == "SHIFT" && uppercase -> onAccent
            else -> primaryText
        }
        val radius = if (isModePill || isSend) 18f else 9f
        val focusStrokePx = dp(2f)
        val bg = FocusMemoryController.createFocusableBackground(context, baseColor, radius).apply {
            if (!isSend) setStroke(dp(1f), borderColor)
        }
        val keyBg = wrapWithStrokeInset(bg, focusStrokePx)

        val commonParams = LayoutParams(0, dp(42f), weight).apply {
            marginStart = dp(3f)
            marginEnd = dp(3f)
        }

        val keyListener = OnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val targetCol = if (col == 0) rowSize - 1 else col - 1
                    rowViews.getOrNull(row)?.getOrNull(targetCol)?.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val targetCol = if (col == rowSize - 1) 0 else col + 1
                    rowViews.getOrNull(row)?.getOrNull(targetCol)?.requestFocus()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> row == 0
                KeyEvent.KEYCODE_DPAD_DOWN -> row == rowViews.lastIndex
                KeyEvent.KEYCODE_DEL -> {
                    onBackspace()
                    true
                }
                else -> false
            }
        }

        if (isIconOnly) {
            return FrameLayout(context).apply {
                tag = token
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                clipChildren = false
                clipToPadding = false
                background = keyBg
                contentDescription = if (token == "BACKSPACE") "Backspace" else "Close keyboard"
                layoutParams = commonParams
                addView(ImageView(context).apply {
                    setImageResource(if (token == "BACKSPACE") R.drawable.ic_backspace else R.drawable.ic_close)
                    setColorFilter(primaryText)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(19f), dp(19f), Gravity.CENTER)
                })
                setOnFocusChangeListener { v, hasFocus ->
                    FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, focusRing)
                    if (hasFocus) bg.setStroke(focusStrokePx, focusRing) else bg.setStroke(dp(1f), borderColor)
                }
                setOnClickListener { handleToken(token) }
                setOnKeyListener(keyListener)
            }
        }

        if (isSend) {
            return LinearLayout(context).apply {
                tag = token
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                clipChildren = false
                clipToPadding = false
                background = keyBg
                contentDescription = "Send message"
                layoutParams = commonParams
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_send)
                    setColorFilter(onAccent)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LayoutParams(dp(16f), dp(16f)).apply {
                        marginEnd = dp(6f)
                    }
                })
                addView(TextView(context).apply {
                    text = "Send"
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(onAccent)
                })
                setOnFocusChangeListener { v, hasFocus ->
                    val sendRing = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING_DARK
                    FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, sendRing)
                    if (hasFocus) bg.setStroke(focusStrokePx, sendRing) else bg.setStroke(0, Color.TRANSPARENT)
                }
                setOnClickListener { handleToken(token) }
                setOnKeyListener(keyListener)
            }
        }

        val display = when {
            token == "SHIFT" -> if (uppercase) "ABC" else "abc"
            token == "SPACE" -> "Space"
            mode == Mode.ABC && token.length == 1 && uppercase -> token.uppercase()
            else -> token
        }

        return TextView(context).apply {
            tag = token
            text = display
            textSize = if (display.length > 2) 12f else 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textColor)
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = keyBg
            layoutParams = commonParams
            setOnFocusChangeListener { v, hasFocus ->
                val isAccentShift = token == "SHIFT" && uppercase
                val ringColor = if (isAccentShift) {
                    if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING_DARK
                } else {
                    focusRing
                }
                FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, ringColor)
                if (hasFocus) {
                    bg.setStroke(focusStrokePx, ringColor)
                } else if (isAccentShift) {
                    bg.setStroke(0, Color.TRANSPARENT)
                } else {
                    bg.setStroke(dp(1f), borderColor)
                }
            }
            setOnClickListener { handleToken(token) }
            setOnKeyListener(keyListener)
        }
    }

    private fun handleToken(token: String) {
        when (token) {
            "SHIFT" -> {
                uppercase = !uppercase
                rebuildKeys()
            }
            "BACKSPACE" -> onBackspace()
            "SPACE" -> onKeyInput(" ")
            "SEND" -> onSend()
            "123" -> setMode(Mode.NUM_SYM)
            "ABC" -> setMode(Mode.ABC)
            "áé" -> setMode(Mode.ACCENTS)
            "Emoji" -> onOpenEmoji()
            "CLOSE" -> onDismiss()
            else -> onKeyInput(if (mode == Mode.ABC && uppercase) token.uppercase() else token)
        }
    }

    private fun wrapWithStrokeInset(drawable: GradientDrawable, strokePx: Int): LayerDrawable {
        val inset = (strokePx / 2).coerceAtLeast(1)
        return LayerDrawable(arrayOf<Drawable>(drawable)).apply {
            setLayerInset(0, inset, inset, inset, inset)
        }
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        private val COLOR_TRAY_DARK = Color.parseColor("#111B21")
        private val COLOR_KEY_DARK = Color.parseColor("#2A3942")
        private val COLOR_PILL_DARK = Color.parseColor("#202C33")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_FOCUS_RING_DARK = Color.parseColor("#25D366")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")

        private val COLOR_TRAY_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_KEY_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_PILL_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#D1D7DB")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_FOCUS_RING_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
    }
}
