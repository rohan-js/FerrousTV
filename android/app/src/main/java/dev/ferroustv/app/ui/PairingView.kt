package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.ferroustv.app.R
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Side-by-side 10-foot WhatsApp pairing view (Google Stitch Screen 3 × zapfast).
 * Sized specifically for a 960×540dp (720p) TV canvas with strict 5% overscan safe area
 * so the QR card, countdown, pairing code, and 3×4 D-Pad numpad never clip vertically.
 */
class PairingView @JvmOverloads constructor(
    context: Context,
    private val focusMemory: FocusMemoryController = FocusMemoryController(),
    private val onRequestPairCode: (countryCode: String, phoneDigits: String) -> Unit = { _, _ -> },
    private val onRefreshQr: () -> Unit = {},
    private val onClose: () -> Unit = {}
) : LinearLayout(context) {

    // Dynamic palette state
    private var isLightTheme: Boolean = false
    private var currentQrBitmap: Bitmap? = null
    private var lastQrPayload: String? = null
    private var countdownTimer: CountDownTimer? = null
    private var currentPairCode: String = "---- ----"
    private val qrGenToken = AtomicInteger(0)
    private var qrExecutor: ExecutorService? = null
    private var autoRefreshRunnable: Runnable? = null
    private var detached = false

    // Views updated on theme change or events
    private lateinit var brandTitleView: TextView
    private lateinit var brandIconCircle: FrameLayout
    private lateinit var brandIconView: ImageView
    private lateinit var e2ePill: LinearLayout
    private lateinit var e2eTextView: TextView
    private lateinit var e2eIconView: ImageView
    private lateinit var closeBtn: FrameLayout
    private lateinit var closeIconView: ImageView

    private lateinit var qrCard: LinearLayout
    private lateinit var qrImageView: ImageView
    private lateinit var qrCaptionView: TextView
    private lateinit var qrRefreshPill: LinearLayout
    private lateinit var qrRefreshIcon: ImageView
    private lateinit var qrStatusView: TextView

    private lateinit var rightCard: LinearLayout
    private lateinit var headingView: TextView
    private lateinit var stepsViews: MutableList<TextView>
    private lateinit var stepBadges: MutableList<TextView>
    private lateinit var pairCodeLabel: TextView
    private lateinit var pairCodeContainer: LinearLayout
    private lateinit var pairCodeView: TextView
    private lateinit var countryCodeView: TextView
    private lateinit var phoneInputView: TextView
    private lateinit var phoneStatusView: TextView
    private lateinit var disclaimerView: TextView
    private val padButtons = mutableListOf<Pair<View, String>>()

    private var selectedCountryIndex = 0
    private val countryCodes = listOf(
        "+1 US", "+1 CA", "+44 UK", "+91 IN", "+61 AU",
        "+49 DE", "+33 FR", "+34 ES", "+39 IT", "+31 NL",
        "+41 CH", "+46 SE", "+55 BR", "+52 MX", "+54 AR",
        "+27 ZA", "+20 EG", "+234 NG", "+971 AE", "+966 SA",
        "+90 TR", "+7 RU", "+81 JP", "+82 KR", "+65 SG",
        "+60 MY", "+62 ID", "+63 PH", "+66 TH", "+84 VN",
        "+92 PK", "+880 BD", "+94 LK", "+64 NZ"
    )
    private val phoneDigits = StringBuilder()

    init {
        orientation = VERTICAL
        setPadding(dp(44f), dp(18f), dp(44f), dp(14f))
        clipChildren = false
        clipToPadding = false
        stepsViews = mutableListOf()
        stepBadges = mutableListOf()

        buildHeader()
        buildSplitContent()
        buildFooter()
        applyTheme(false)
    }

    private fun buildHeader() {
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
        }

        // Brand badge: emerald circle + ic_nav_chat
        brandIconCircle = FrameLayout(context).apply {
            layoutParams = LayoutParams(dp(34f), dp(34f)).apply {
                marginEnd = dp(10f)
            }
        }
        brandIconView = ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_chat)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = context.getString(R.string.app_name)
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        }
        brandIconCircle.addView(brandIconView)
        header.addView(brandIconCircle)

        brandTitleView = TextView(context).apply {
            text = context.getString(R.string.app_name)
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(12f)
            }
        }
        header.addView(brandTitleView)

        // End-to-end encrypted pill
        e2ePill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(4f), dp(10f), dp(4f))
        }
        e2eIconView = ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_lock)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(dp(13f), dp(13f)).apply {
                marginEnd = dp(5f)
            }
        }
        e2eTextView = TextView(context).apply {
            text = "End-to-end encrypted"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
        }
        e2ePill.addView(e2eIconView)
        e2ePill.addView(e2eTextView)
        header.addView(e2ePill)

        // Spacer
        header.addView(View(context).apply {
            layoutParams = LayoutParams(0, 1, 1f)
        })

        // Close / Back button
        closeBtn = FrameLayout(context).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            contentDescription = context.getString(R.string.media_close)
            layoutParams = LayoutParams(dp(38f), dp(38f))
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.MODAL, 99L)
            }
            setOnClickListener { onClose() }
        }
        closeIconView = ImageView(context).apply {
            setImageResource(R.drawable.ic_close)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        }
        closeBtn.addView(closeIconView)
        header.addView(closeBtn)

        addView(header)
    }

    private fun buildSplitContent() {
        val splitRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            clipChildren = false
            clipToPadding = false
        }

        // Left column: 210dp white rounded QR card (guaranteed zero vertical clipping on 720p)
        val qrColumn = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 0.92f).apply {
                marginEnd = dp(20f)
            }
        }

        qrCard = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18f).toFloat()
                setColor(Color.WHITE)
            }
        }
        qrImageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "WhatsApp Pairing QR Code"
            layoutParams = LayoutParams(dp(210f), dp(210f))
        }
        qrCard.addView(qrImageView)
        qrColumn.addView(qrCard)

        qrCaptionView = TextView(context).apply {
            text = "Scan with WhatsApp → Linked Devices"
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            }
        }
        qrColumn.addView(qrCaptionView)

        // Refresh QR pill with ic_autorenew icon + countdown
        qrRefreshPill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.MODAL, 100L)
            }
            setOnClickListener { onRefreshQr() }
        }
        qrRefreshIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_autorenew)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(dp(16f), dp(16f)).apply {
                marginEnd = dp(6f)
            }
        }
        qrStatusView = TextView(context).apply {
            text = "${context.getString(R.string.pairing_refresh_qr)} • 20s"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
        }
        qrRefreshPill.addView(qrRefreshIcon)
        qrRefreshPill.addView(qrStatusView)
        qrColumn.addView(qrRefreshPill)

        splitRow.addView(qrColumn)

        // Right column: instructions + pairing code + compact 3×4 D-Pad numpad
        rightCard = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20f), dp(10f), dp(20f), dp(10f))
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1.08f)
            clipChildren = false
            clipToPadding = false
        }

        headingView = TextView(context).apply {
            text = context.getString(R.string.pairing_title)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.START
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6f)
            }
        }
        rightCard.addView(headingView)

        val steps = listOf(
            "1" to context.getString(R.string.pairing_step_1).removePrefix("1. "),
            "2" to context.getString(R.string.pairing_step_2).removePrefix("2. "),
            "3" to context.getString(R.string.pairing_step_3).removePrefix("3. ")
        )
        for ((num, label) in steps) {
            val stepRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(3f)
                }
            }
            val badge = TextView(context).apply {
                text = num
                textSize = 10f
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                layoutParams = LayoutParams(dp(18f), dp(18f)).apply {
                    marginEnd = dp(8f)
                }
            }
            val text = TextView(context).apply {
                text = label
                textSize = 12f
            }
            stepBadges.add(badge)
            stepsViews.add(text)
            stepRow.addView(badge)
            stepRow.addView(text)
            rightCard.addView(stepRow)
        }

        // Pair code box (XXXX-XXXX)
        pairCodeLabel = TextView(context).apply {
            text = "LINKING CODE"
            textSize = 10f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.1f
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
                bottomMargin = dp(2f)
            }
        }
        rightCard.addView(pairCodeLabel)

        pairCodeContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(6f), dp(16f), dp(6f))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6f)
            }
        }
        pairCodeView = TextView(context).apply {
            text = currentPairCode
            textSize = 26f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }
        pairCodeContainer.addView(pairCodeView)
        rightCard.addView(pairCodeContainer)

        // Country code + phone input readout
        val inputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6f)
            }
        }
        countryCodeView = TextView(context).apply {
            text = countryCodes[selectedCountryIndex]
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.MODAL, 200L)
            }
            setOnClickListener {
                selectedCountryIndex = (selectedCountryIndex + 1) % countryCodes.size
                text = countryCodes[selectedCountryIndex]
            }
        }
        phoneInputView = TextView(context).apply {
            text = context.getString(R.string.pairing_phone_hint)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        inputRow.addView(countryCodeView)
        inputRow.addView(phoneInputView)
        rightCard.addView(inputRow)

        phoneStatusView = TextView(context).apply {
            text = ""
            textSize = 11f
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(2f)
            }
        }
        rightCard.addView(phoneStatusView)

        // Compact 3×4 D-Pad numeric pad with vector backspace & check
        val padKeys = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("BACKSPACE", "0", "SUBMIT")
        )
        var padId = 300L
        for (rowKeys in padKeys) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                clipChildren = false
                clipToPadding = false
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(4f)
                }
            }
            for (key in rowKeys) {
                val btnId = padId++
                val keyView: View = if (key == "BACKSPACE" || key == "SUBMIT") {
                    FrameLayout(context).apply {
                        isFocusable = true
                        isFocusableInTouchMode = false
                        isClickable = true
                        contentDescription = if (key == "BACKSPACE") "Delete digit" else "Request pairing code"
                        layoutParams = LayoutParams(dp(74f), dp(36f)).apply {
                            marginStart = dp(4f)
                            marginEnd = dp(4f)
                        }
                        val icon = ImageView(context).apply {
                            setImageResource(
                                if (key == "BACKSPACE") R.drawable.ic_backspace else R.drawable.ic_check
                            )
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
                        }
                        addView(icon)
                        setOnFocusChangeListener { v, hasFocus ->
                            FocusMemoryController.applyFocusAnimation(v, hasFocus)
                            if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.MODAL, btnId)
                        }
                        setOnClickListener { handlePadKey(key) }
                    }
                } else {
                    TextView(context).apply {
                        text = key
                        textSize = 15f
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        isFocusable = true
                        isFocusableInTouchMode = false
                        isClickable = true
                        layoutParams = LayoutParams(dp(74f), dp(36f)).apply {
                            marginStart = dp(4f)
                            marginEnd = dp(4f)
                        }
                        setOnFocusChangeListener { v, hasFocus ->
                            FocusMemoryController.applyFocusAnimation(v, hasFocus)
                            if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.MODAL, btnId)
                        }
                        setOnClickListener { handlePadKey(key) }
                    }
                }
                padButtons.add(keyView to key)
                row.addView(keyView)
            }
            rightCard.addView(row)
        }

        splitRow.addView(rightCard)
        addView(splitRow)
    }

    private fun buildFooter() {
        disclaimerView = TextView(context).apply {
            text = context.getString(R.string.disclaimer_body)
            textSize = 11f
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
            }
        }
        addView(disclaimerView)
    }

    fun applyTheme(isLight: Boolean) {
        isLightTheme = isLight
        val bg = if (isLight) COLOR_BG_LIGHT else COLOR_BG_DARK
        val surface = if (isLight) COLOR_SURFACE_LIGHT else COLOR_SURFACE_DARK
        val elevated = if (isLight) COLOR_ELEVATED_LIGHT else COLOR_ELEVATED_DARK
        val keyBg = if (isLight) COLOR_SURFACE_LIGHT else COLOR_KEY_DARK
        val border = if (isLight) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val primary = if (isLight) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondary = if (isLight) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accent = accentColor()
        val onAccent = if (isLight) Color.WHITE else Color.parseColor("#0B141A")

        setBackgroundColor(bg)

        // Header
        brandIconCircle.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
        }
        brandIconView.setColorFilter(onAccent)
        brandTitleView.setTextColor(primary)

        e2ePill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12f).toFloat()
            setColor(Color.argb(30, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setStroke(dp(1f), Color.argb(80, Color.red(accent), Color.green(accent), Color.blue(accent)))
        }
        e2eIconView.setColorFilter(accent)
        e2eTextView.setTextColor(accent)

        closeBtn.background = FocusMemoryController.createPillBackground(
            context, surface, border, 1f, accent
        )
        closeIconView.setColorFilter(primary)

        // Left QR column
        qrCard.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18f).toFloat()
            setColor(Color.WHITE)
            setStroke(dp(1f), border)
        }
        qrCaptionView.setTextColor(secondary)
        qrRefreshPill.background = FocusMemoryController.createPillBackground(
            context, surface, border, 1f, accent
        )
        qrRefreshIcon.setColorFilter(accent)
        qrStatusView.setTextColor(primary)

        // Right card
        rightCard.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f).toFloat()
            setColor(surface)
            setStroke(dp(1f), border)
        }
        headingView.setTextColor(primary)
        for (badge in stepBadges) {
            badge.setTextColor(onAccent)
            badge.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
        }
        for (step in stepsViews) {
            step.setTextColor(secondary)
        }
        pairCodeLabel.setTextColor(secondary)
        pairCodeContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12f).toFloat()
            setColor(elevated)
            setStroke(dp(1f), border)
        }
        pairCodeView.setTextColor(accent)

        countryCodeView.background = createInsetFocusBackground(
            fillColor = keyBg,
            strokeColor = border,
            cornerRadiusDp = 10f,
            focusStrokeColor = accent
        )
        countryCodeView.setTextColor(primary)

        phoneInputView.setTextColor(primary)
        phoneInputView.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10f).toFloat()
            setColor(elevated)
            setStroke(dp(1f), border)
        }
        phoneStatusView.setTextColor(secondary)

        val submitFocusRing = if (isLight) COLOR_ACCENT_FOCUS_LIGHT else COLOR_ACCENT_FOCUS_DARK
        for ((view, key) in padButtons) {
            val isSubmit = key == "SUBMIT"
            val fill = if (isSubmit) accent else keyBg
            view.background = createInsetFocusBackground(
                fillColor = fill,
                strokeColor = if (isSubmit) Color.TRANSPARENT else border,
                cornerRadiusDp = 10f,
                focusStrokeColor = if (isSubmit) submitFocusRing else accent
            )
            if (view is FrameLayout && view.childCount > 0) {
                val icon = view.getChildAt(0) as? ImageView
                icon?.setColorFilter(if (isSubmit) onAccent else primary)
            } else if (view is TextView) {
                view.setTextColor(primary)
            }
        }

        disclaimerView.setTextColor(secondary)
    }

    private fun handlePadKey(key: String) {
        when (key) {
            "BACKSPACE" -> if (phoneDigits.isNotEmpty()) {
                phoneDigits.deleteCharAt(phoneDigits.length - 1)
            }
            "SUBMIT" -> {
                if (phoneDigits.length >= 7) {
                    val code = countryCodes[selectedCountryIndex].substringBefore(" ")
                    onRequestPairCode(code, phoneDigits.toString())
                    setPhoneStatus("Requesting pairing code…")
                } else {
                    setPhoneStatus("Enter at least 7 digits")
                }
            }
            else -> if (phoneDigits.length < 15) {
                phoneDigits.append(key)
            }
        }
        phoneInputView.text = if (phoneDigits.isEmpty()) context.getString(R.string.pairing_phone_hint) else phoneDigits.toString()
    }

    fun setPhoneStatus(message: String) {
        phoneStatusView.text = message
        phoneStatusView.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
    }

    fun clearQrCode() {
        qrGenToken.incrementAndGet()
        lastQrPayload = null
        countdownTimer?.cancel()
        countdownTimer = null
        autoRefreshRunnable?.let { removeCallbacks(it) }
        autoRefreshRunnable = null
        qrImageView.setImageDrawable(null)
        val oldBitmap = currentQrBitmap
        currentQrBitmap = null
        if (oldBitmap != null && !oldBitmap.isRecycled) {
            oldBitmap.recycle()
        }
        qrStatusView.text = context.getString(R.string.pairing_refresh_qr)
    }

    /**
     * Renders a crisp high-contrast black-on-white QR bitmap off the main thread.
     * Recycles the previous Bitmap to avoid heap growth on 991 MB MiTV4I devices.
     */
    fun updateQrCode(qrPayload: String, expiresInSec: Int = 20) {
        if (qrPayload.isBlank()) return
        if (qrPayload == lastQrPayload && currentQrBitmap != null && !currentQrBitmap!!.isRecycled) {
            return
        }
        lastQrPayload = qrPayload
        val token = qrGenToken.incrementAndGet()
        autoRefreshRunnable?.let { removeCallbacks(it) }
        autoRefreshRunnable = null
        qrStatusView.text = "${context.getString(R.string.pairing_refresh_qr)} • Rendering…"

        val submitted = synchronized(this) {
            if (detached) {
                false
            } else {
                try {
                    val executor = ensureQrExecutor()
                    executor.execute {
                        val encodedBitmap: Bitmap? = runCatching {
                            val size = 512
                            val hints = mapOf(
                                EncodeHintType.MARGIN to 4,
                                EncodeHintType.CHARACTER_SET to "UTF-8"
                            )
                            val matrix = QRCodeWriter().encode(qrPayload, BarcodeFormat.QR_CODE, size, size, hints)
                            val pixels = IntArray(size * size)
                            for (y in 0 until size) {
                                val offset = y * size
                                for (x in 0 until size) {
                                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                                }
                            }
                            Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).apply {
                                setPixels(pixels, 0, size, 0, 0, size, size)
                            }
                        }.getOrNull()

                        post {
                            if (detached || !isAttachedToWindow || token != qrGenToken.get()) {
                                if (encodedBitmap != null && !encodedBitmap.isRecycled) {
                                    encodedBitmap.recycle()
                                }
                                return@post
                            }
                            if (encodedBitmap == null) {
                                qrStatusView.text = "Unable to render QR"
                                return@post
                            }
                            val oldBitmap = currentQrBitmap
                            currentQrBitmap = encodedBitmap
                            qrImageView.setImageBitmap(encodedBitmap)
                            if (oldBitmap != null && oldBitmap !== encodedBitmap && !oldBitmap.isRecycled) {
                                oldBitmap.recycle()
                            }
                            startCountdown(expiresInSec)
                        }
                    }
                    true
                } catch (_: RejectedExecutionException) {
                    false
                }
            }
        }
        if (!submitted && !detached) {
            lastQrPayload = null
            qrStatusView.text = "Unable to render QR"
        }
    }

    @Synchronized
    private fun ensureQrExecutor(): ExecutorService {
        val existing = qrExecutor
        if (existing != null && !existing.isShutdown && !existing.isTerminated) {
            return existing
        }
        return Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "ferroustv-qr-gen").apply { isDaemon = true }
        }.also { qrExecutor = it }
    }

    private fun startCountdown(seconds: Int) {
        countdownTimer?.cancel()
        autoRefreshRunnable?.let { removeCallbacks(it) }
        autoRefreshRunnable = null
        qrStatusView.text = "${context.getString(R.string.pairing_refresh_qr)} • ${seconds}s"
        if (seconds <= 0) return
        countdownTimer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val rem = (millisUntilFinished / 1000L).coerceAtLeast(1L)
                qrStatusView.text = "${context.getString(R.string.pairing_refresh_qr)} • ${rem}s"
            }

            override fun onFinish() {
                if (detached || !isAttachedToWindow || visibility != View.VISIBLE) return
                // Let whatsapp-rust rotate the QR over the live Noise XX WebSocket
                // instead of tearing down and restarting the connection mid-scan.
                qrStatusView.text = "${context.getString(R.string.pairing_refresh_qr)} • Updating…"
            }
        }.start()
    }

    /**
     * Displays the 8-character WhatsApp link code formatted as `XXXX-XXXX`.
     */
    fun showPairCode(rawCode: String) = updatePairCode(rawCode)

    fun updatePairCode(rawCode: String) {
        val clean = rawCode.replace("-", "").replace(" ", "").uppercase()
        if (clean.isEmpty()) {
            currentPairCode = "---- ----"
            pairCodeView.text = currentPairCode
            setPhoneStatus("")
            return
        }
        currentPairCode = if (clean.length == 8) {
            "${clean.substring(0, 4)}-${clean.substring(4, 8)}"
        } else {
            clean
        }
        pairCodeView.text = currentPairCode
        setPhoneStatus("Enter this code on your phone")
    }

    fun requestInitialFocus() {
        countryCodeView.post { countryCodeView.requestFocus() }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        detached = false
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        detached = true
        lastQrPayload = null
        qrGenToken.incrementAndGet()
        synchronized(this) {
            qrExecutor?.shutdownNow()
            qrExecutor = null
        }
        countdownTimer?.cancel()
        countdownTimer = null
        autoRefreshRunnable?.let { removeCallbacks(it) }
        autoRefreshRunnable = null
        val old = currentQrBitmap
        currentQrBitmap = null
        if (old != null && !old.isRecycled) {
            qrImageView.setImageDrawable(null)
            old.recycle()
        }
    }

    private fun createInsetFocusBackground(
        fillColor: Int,
        strokeColor: Int,
        cornerRadiusDp: Float,
        focusStrokeColor: Int
    ): StateListDrawable {
        val radiusPx = FocusMemoryController.dpToPx(context, cornerRadiusDp)
        val normalStrokePx = if (strokeColor == Color.TRANSPARENT) 0 else FocusMemoryController.dpToPxInt(context, 1f)
        val focusStrokePx = FocusMemoryController.dpToPxInt(context, 2f)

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

    private fun accentColor(): Int = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        private val COLOR_BG_DARK = Color.parseColor("#0B141A")
        private val COLOR_SURFACE_DARK = Color.parseColor("#111B21")
        private val COLOR_ELEVATED_DARK = Color.parseColor("#202C33")
        private val COLOR_KEY_DARK = Color.parseColor("#2A3942")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_ACCENT_FOCUS_DARK = Color.parseColor("#25D366")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")

        private val COLOR_BG_LIGHT = Color.parseColor("#EFEAE2")
        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_ELEVATED_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_ACCENT_FOCUS_LIGHT = Color.WHITE
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
    }
}
