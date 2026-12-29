package dev.ferroustv.app.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.ferroustv.app.R

/**
 * Shared 4-digit D-Pad numpad dialog (Google Stitch Screen 10 × zapfast) used for:
 * - Whole-app lock
 * - Locked chats folder unlock
 * - PIN setup / change
 * Supports Dark/Light theming, vector icons, and exponential lockout countdown.
 */
class PinLockDialog @JvmOverloads constructor(
    context: Context,
    private val title: String = "App & Chat Lock",
    private val subtitle: String = "Enter your 4-digit PIN",
    private val verifyPin: (String) -> Boolean,
    private val onSuccess: (String) -> Unit,
    private val initialLockoutSeconds: Long = 0L,
    private val isLightTheme: Boolean = false,
    private val allowCancel: Boolean = true
) : Dialog(context) {

    private val digits = StringBuilder()
    private val dotViews = mutableListOf<View>()
    private val statusView: TextView
    private var failedAttempts = 0
    private var lockoutTimer: CountDownTimer? = null
    private var lockedOut = false

    private val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
    private val onAccent = if (isLightTheme) Color.WHITE else Color.parseColor("#0B141A")
    private val surface = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_SURFACE_DARK
    private val keyBgColor = if (isLightTheme) COLOR_ELEVATED_LIGHT else COLOR_KEY_DARK
    private val borderColor = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
    private val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
    private val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
    private val warningColor = if (isLightTheme) COLOR_WARNING_LIGHT else COLOR_WARNING
    private val dangerColor = if (isLightTheme) COLOR_DANGER_LIGHT else COLOR_DANGER_DARK

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20f).toFloat()
                setColor(surface)
                setStroke(dp(1f), borderColor)
            }
            val pad = dp(26f)
            setPadding(pad, pad, pad, pad)
            clipChildren = false
            clipToPadding = false
        }

        // Emerald-tinted circular ic_nav_lock badge
        val badge = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(36, Color.red(accent), Color.green(accent), Color.blue(accent)))
            }
            layoutParams = LinearLayout.LayoutParams(dp(56f), dp(56f)).apply {
                bottomMargin = dp(12f)
            }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_nav_lock)
                setColorFilter(accent)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(dp(28f), dp(28f), Gravity.CENTER)
            })
        }
        root.addView(badge)

        val titleView = TextView(context).apply {
            text = title
            textSize = 20f
            gravity = Gravity.CENTER
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(primaryText)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(titleView)

        statusView = TextView(context).apply {
            text = subtitle
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(secondaryText)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4f)
                bottomMargin = dp(16f)
            }
        }
        root.addView(statusView)

        // 4 crisp dot indicators
        val dotsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(18f)
            }
        }
        for (i in 0 until 4) {
            val dot = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(14f), dp(14f)).apply {
                    marginStart = dp(8f)
                    marginEnd = dp(8f)
                }
            }
            dotViews.add(dot)
            dotsRow.addView(dot)
        }
        root.addView(dotsRow)
        updateDots()

        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("BACKSPACE", "0", "CHECK")
        )
        var firstButton: View? = null

        for (rowKeys in rows) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(8f)
                }
            }
            for (token in rowKeys) {
                val isSubmit = token == "CHECK"
                val bg = FocusMemoryController.createFocusableBackground(
                    context,
                    if (isSubmit) accent else keyBgColor,
                    12f
                ).apply {
                    if (!isSubmit) setStroke(dp(1f), borderColor)
                }

                val btn: View = if (token == "BACKSPACE" || token == "CHECK") {
                    FrameLayout(context).apply {
                        isFocusable = true
                        isFocusableInTouchMode = false
                        isClickable = true
                        background = bg
                        contentDescription = if (token == "BACKSPACE") "Delete digit" else "Confirm PIN"
                        layoutParams = LinearLayout.LayoutParams(dp(82f), dp(48f)).apply {
                            marginStart = dp(5f)
                            marginEnd = dp(5f)
                        }
                        addView(ImageView(context).apply {
                            setImageResource(
                                if (token == "BACKSPACE") R.drawable.ic_backspace else R.drawable.ic_check
                            )
                            setColorFilter(if (isSubmit) onAccent else primaryText)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = FrameLayout.LayoutParams(dp(22f), dp(22f), Gravity.CENTER)
                        })
                        setOnFocusChangeListener { v, hasFocus ->
                            val focusStroke = if (isSubmit && isLightTheme) COLOR_ACCENT_LIGHT else if (isSubmit) COLOR_ACCENT_FOCUS_DARK else accent
                            FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, focusStroke)
                            if (!hasFocus && !isSubmit) bg.setStroke(dp(1f), borderColor)
                        }
                        setOnClickListener { handleKey(token) }
                    }
                } else {
                    TextView(context).apply {
                        text = token
                        textSize = 20f
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        isFocusable = true
                        isFocusableInTouchMode = false
                        isClickable = true
                        background = bg
                        setTextColor(primaryText)
                        layoutParams = LinearLayout.LayoutParams(dp(82f), dp(48f)).apply {
                            marginStart = dp(5f)
                            marginEnd = dp(5f)
                        }
                        setOnFocusChangeListener { v, hasFocus ->
                            FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, accent)
                            if (!hasFocus) bg.setStroke(dp(1f), borderColor)
                        }
                        setOnClickListener { handleKey(token) }
                    }
                }
                if (firstButton == null) firstButton = btn
                row.addView(btn)
            }
            root.addView(row)
        }

        // Subtle Cancel action
        val cancelBg = FocusMemoryController.createFocusableBackground(context, Color.TRANSPARENT, 16f)
        val cancelBtn = TextView(context).apply {
            text = "Cancel"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(secondaryText)
            gravity = Gravity.CENTER
            isFocusable = allowCancel
            isFocusableInTouchMode = false
            isClickable = allowCancel
            visibility = if (allowCancel) View.VISIBLE else View.GONE
            background = cancelBg
            setPadding(dp(20f), dp(8f), dp(20f), dp(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus, cancelBg, accent)
                setTextColor(if (hasFocus) primaryText else secondaryText)
            }
            setOnClickListener { dismiss() }
        }
        root.addView(cancelBtn)

        setCancelable(allowCancel)
        setCanceledOnTouchOutside(allowCancel)
        setContentView(root)
        setOnShowListener { firstButton?.requestFocus() }
        setOnDismissListener { lockoutTimer?.cancel() }

        if (initialLockoutSeconds > 0) {
            startLockout(initialLockoutSeconds)
        }
    }

    private fun handleKey(token: String) {
        when (token) {
            "BACKSPACE" -> {
                if (lockedOut) return
                if (digits.isNotEmpty()) digits.deleteCharAt(digits.length - 1)
                updateDots()
            }
            "CHECK" -> {
                if (lockedOut) return
                if (digits.length == 4) {
                    submitPin()
                } else {
                    statusView.setTextColor(warningColor)
                    statusView.text = "Enter all 4 digits"
                }
            }
            else -> {
                if (lockedOut || digits.length >= 4) return
                digits.append(token)
                updateDots()
                if (digits.length == 4) {
                    submitPin()
                }
            }
        }
    }

    private fun submitPin() {
        val candidate = digits.toString()
        if (verifyPin(candidate)) {
            failedAttempts = 0
            onSuccess(candidate)
            dismiss()
        } else {
            failedAttempts++
            digits.clear()
            updateDots()
            val lockoutSec = computeExponentialLockoutSeconds(failedAttempts)
            if (lockoutSec > 0) {
                startLockout(lockoutSec)
            } else {
                statusView.setTextColor(dangerColor)
                statusView.text = "Incorrect PIN. Try again."
            }
        }
    }

    private fun updateDots() {
        val outlineColor = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        dotViews.forEachIndexed { index, dot ->
            val filled = index < digits.length
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (filled) {
                    setColor(accent)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2f), outlineColor)
                }
            }
        }
    }

    fun applyServerLockout(retryAfterSecs: Int) {
        if (retryAfterSecs > 0) {
            digits.clear()
            updateDots()
            startLockout(retryAfterSecs.toLong())
        }
    }

    private fun startLockout(seconds: Long) {
        lockedOut = true
        lockoutTimer?.cancel()
        statusView.setTextColor(dangerColor)
        lockoutTimer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val rem = (millisUntilFinished / 1000L).coerceAtLeast(1L)
                statusView.text = "Too many attempts. Locked for ${rem}s."
            }

            override fun onFinish() {
                lockedOut = false
                statusView.setTextColor(secondaryText)
                statusView.text = subtitle
            }
        }.start()
    }

    private fun computeExponentialLockoutSeconds(attempts: Int): Long {
        if (attempts < 3) return 0L
        val exp = (attempts - 3).coerceAtMost(6)
        return 15L * (1L shl exp) // 15s, 30s, 60s, 120s, 240s, 480s, 960s
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        private val COLOR_SURFACE_DARK = Color.parseColor("#111B21")
        private val COLOR_KEY_DARK = Color.parseColor("#2A3942")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_ACCENT_FOCUS_DARK = Color.parseColor("#25D366")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")

        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_ELEVATED_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")

        private val COLOR_DANGER_DARK = Color.parseColor("#EA4335")
        private val COLOR_DANGER_LIGHT = Color.parseColor("#EA0038")
        private val COLOR_WARNING = Color.parseColor("#F5A623")
        private val COLOR_WARNING_LIGHT = Color.parseColor("#B06000")
    }
}
