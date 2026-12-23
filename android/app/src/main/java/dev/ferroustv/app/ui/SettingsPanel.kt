package dev.ferroustv.app.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.ferroustv.app.R

/**
 * 10-foot D-Pad Settings drawer (Google Stitch Screen 10 × zapfast) with:
 * - Rounded left drawer corners + subtle border + dimmed scrim background
 * - Leading crisp VectorDrawable icons on every row
 * - Section headers
 * - zapfast shape-changing pill toggle switches (ON = emerald filled + check mark, OFF = outlined grey)
 */
class SettingsPanel @JvmOverloads constructor(
    context: Context,
    private val focusMemory: FocusMemoryController = FocusMemoryController(),
    private val callbacks: Callbacks
) : ScrollView(context) {

    data class State(
        val isLightTheme: Boolean = false,
        val languageCode: String = "system",
        val backgroundSyncEnabled: Boolean = false,
        val hideNotificationPreview: Boolean = true,
        val pinLockEnabled: Boolean = false,
        val experimentalGroupCalls: Boolean = false,
        val demoMode: Boolean = false,
        val cacheSizeLabel: String = "0 MB",
        val activeAccountLabel: String = "Account 1"
    )

    var onToggleDemoMode: (() -> Unit)? = null
    var onUnlinkAccount: (() -> Unit)? = null

    interface Callbacks {
        fun onSwitchAccount()
        fun onToggleTheme(lightTheme: Boolean)
        fun onSelectLanguage(code: String)
        fun onToggleBackgroundSync(enabled: Boolean)
        fun onToggleHidePreview(hide: Boolean)
        fun onConfigurePinLock()
        fun onEditQuickReplies()
        fun onToggleExperimentalGroupCalls(enabled: Boolean)
        fun onClearCache()
        fun onClose()
    }

    private val listContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val pad = FocusMemoryController.dpToPx(context, 22f).toInt()
        setPadding(pad, pad, pad, pad)
        clipChildren = false
        clipToPadding = false
    }

    private var currentState: State = State()
    private var firstRow: View? = null
    private val rowViews = mutableMapOf<Long, View>()
    private var lastFocusedRowId: Long? = null

    init {
        isVerticalScrollBarEnabled = false
        clipChildren = false
        clipToPadding = false
        addView(listContainer)
        render(currentState)
    }

    fun applyTheme(isLight: Boolean) {
        if (currentState.isLightTheme != isLight) {
            render(currentState.copy(isLightTheme = isLight))
        } else {
            applyDrawerChrome(isLight)
        }
    }

    fun render(state: State) {
        val hadFocus = hasFocus()
        val restoreId = if (hadFocus) {
            rowViews.entries.firstOrNull { it.value.isFocused }?.key ?: lastFocusedRowId
        } else {
            null
        }
        currentState = state
        val isLight = state.isLightTheme
        applyDrawerChrome(isLight)

        listContainer.removeAllViews()
        firstRow = null
        rowViews.clear()

        val primary = primaryText(isLight)
        val secondary = secondaryText(isLight)
        val accent = accentColor(isLight)
        val border = borderColor(isLight)
        val rowBg = rowBackgroundColor(isLight)

        // Header
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14f)
            }
        }
        headerRow.addView(TextView(context).apply {
            text = context.getString(R.string.settings_title)
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(primary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        // Close icon button
        val closeBtn = FrameLayout(context).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = FocusMemoryController.createPillBackground(context, rowBg, border, 1f, accent)
            contentDescription = context.getString(R.string.media_close)
            layoutParams = LinearLayout.LayoutParams(dp(40f), dp(40f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(primary)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
            })
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.SETTINGS, 99L)
            }
            setOnClickListener { callbacks.onClose() }
        }
        headerRow.addView(closeBtn)
        listContainer.addView(headerRow)

        // Section: Account & Appearance
        addSectionHeader("ACCOUNT & APPEARANCE", secondary)
        addSettingRow(
            id = 1L,
            iconRes = R.drawable.ic_manage_accounts,
            title = context.getString(R.string.nav_accounts),
            subtitle = "Active: ${state.activeAccountLabel}",
            trailingView = null,
            isLight = isLight
        ) { callbacks.onSwitchAccount() }

        addSettingRow(
            id = 2L,
            iconRes = R.drawable.ic_palette,
            title = context.getString(R.string.settings_theme),
            subtitle = if (state.isLightTheme) context.getString(R.string.settings_theme_light) else context.getString(R.string.settings_theme_dark),
            trailingView = null,
            isLight = isLight
        ) { callbacks.onToggleTheme(!state.isLightTheme) }

        addSettingRow(
            id = 3L,
            iconRes = R.drawable.ic_language,
            title = context.getString(R.string.settings_language),
            subtitle = languageLabel(state.languageCode),
            trailingView = null,
            isLight = isLight
        ) { showLanguagePicker() }

        // Section: Privacy & Sync
        addSectionHeader("PRIVACY & SYNC", secondary)
        addSettingRow(
            id = 4L,
            iconRes = R.drawable.ic_nav_lock,
            title = context.getString(R.string.settings_pin_lock),
            subtitle = if (state.pinLockEnabled) context.getString(R.string.settings_pin_enabled) else context.getString(R.string.settings_pin_disabled),
            trailingView = null,
            isLight = isLight
        ) { callbacks.onConfigurePinLock() }

        addSettingRow(
            id = 5L,
            iconRes = R.drawable.ic_nav_lock,
            title = "Hide Message Previews",
            subtitle = if (state.hideNotificationPreview) "Hide sender & message text" else "Show sender & preview",
            trailingView = createToggleSwitchView(state.hideNotificationPreview, isLight),
            isLight = isLight
        ) { callbacks.onToggleHidePreview(!state.hideNotificationPreview) }

        addSettingRow(
            id = 6L,
            iconRes = R.drawable.ic_sync,
            title = context.getString(R.string.settings_background_sync),
            subtitle = if (state.backgroundSyncEnabled) "ON • RemoteMessaging Service" else "OFF • Battery friendly",
            trailingView = createToggleSwitchView(state.backgroundSyncEnabled, isLight),
            isLight = isLight
        ) {
            val next = !state.backgroundSyncEnabled
            if (next) showOemGuideDialog { callbacks.onToggleBackgroundSync(true) }
            else callbacks.onToggleBackgroundSync(false)
        }

        // Section: TV Features & Storage
        addSectionHeader("TV FEATURES & STORAGE", secondary)
        addSettingRow(
            id = 7L,
            iconRes = R.drawable.ic_bolt,
            title = "Quick Replies",
            subtitle = "Customize living-room reply chips",
            trailingView = null,
            isLight = isLight
        ) { callbacks.onEditQuickReplies() }

        addSettingRow(
            id = 8L,
            iconRes = R.drawable.ic_video,
            title = "Experimental Group Calls",
            subtitle = if (state.experimentalGroupCalls) "Enabled (Experimental)" else "Off (Default)",
            trailingView = createToggleSwitchView(state.experimentalGroupCalls, isLight),
            isLight = isLight
        ) { callbacks.onToggleExperimentalGroupCalls(!state.experimentalGroupCalls) }

        addSettingRow(
            id = 9L,
            iconRes = R.drawable.ic_storage,
            title = "Storage & Cache",
            subtitle = "Cached media: ${state.cacheSizeLabel} • Press OK to clear",
            trailingView = null,
            isLight = isLight
        ) { callbacks.onClearCache() }

        addSettingRow(
            id = 10L,
            iconRes = R.drawable.ic_nav_chat,
            title = "Demo Mode",
            subtitle = if (state.demoMode) "ON • Showing sample chats" else "OFF • Live WhatsApp connection",
            trailingView = createToggleSwitchView(state.demoMode, isLight),
            isLight = isLight
        ) { onToggleDemoMode?.invoke() }

        addSettingRow(
            id = 11L,
            iconRes = R.drawable.ic_close,
            title = "Unlink / Sign Out",
            subtitle = "Remove linked WhatsApp account from this TV",
            trailingView = null,
            isLight = isLight
        ) { onUnlinkAccount?.invoke() }

        if (restoreId != null) {
            val target = rowViews[restoreId] ?: firstRow
            target?.post { target.requestFocus() }
        }
    }

    fun requestInitialFocus() {
        firstRow?.post { firstRow?.requestFocus() }
    }

    private fun applyDrawerChrome(isLight: Boolean) {
        val surface = if (isLight) COLOR_SURFACE_LIGHT else COLOR_SURFACE_DARK
        val border = borderColor(isLight)
        val r = dp(16f).toFloat()
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            // Rounded left drawer corners
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            setColor(surface)
            setStroke(dp(1f), border)
        }
        elevation = dp(12f).toFloat()
    }

    private fun addSectionHeader(title: String, color: Int) {
        listContainer.addView(TextView(context).apply {
            text = title
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setTextColor(color)
            setPadding(dp(4f), dp(10f), dp(4f), dp(6f))
        })
    }

    private fun addSettingRow(
        id: Long,
        iconRes: Int,
        title: String,
        subtitle: String,
        trailingView: View?,
        isLight: Boolean,
        onClick: () -> Unit
    ) {
        val accent = accentColor(isLight)
        val primary = primaryText(isLight)
        val secondary = secondaryText(isLight)
        val bgColor = rowBackgroundColor(isLight)
        val border = borderColor(isLight)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            clipChildren = false
            clipToPadding = false
            background = createInsetFocusBackground(
                fillColor = bgColor,
                strokeColor = border,
                cornerRadiusDp = 12f,
                focusStrokeColor = accent
            )
            setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(7f)
            }

            // Leading icon badge
            val iconCircle = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(28, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                    marginEnd = dp(12f)
                }
                addView(ImageView(context).apply {
                    setImageResource(iconRes)
                    setColorFilter(accent)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
                })
            }
            addView(iconCircle)

            // Title + subtitle column
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(context).apply {
                    text = title
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(primary)
                })
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(secondary)
                    setPadding(0, dp(2f), 0, 0)
                })
            }
            addView(textCol)

            if (trailingView != null) {
                addView(trailingView)
            }

            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) {
                    lastFocusedRowId = id
                    focusMemory.rememberFocus(FocusMemoryController.PaneId.SETTINGS, id)
                }
            }
            setOnClickListener { onClick() }
        }

        if (firstRow == null) firstRow = row
        rowViews[id] = row
        listContainer.addView(row)
    }

    /**
     * zapfast shape-changing pill toggle switch:
     * - ON: emerald filled pill + white circular thumb on right with emerald check mark
     * - OFF: outlined grey pill + grey circular thumb on left
     */
    private fun createToggleSwitchView(checked: Boolean, isLight: Boolean): View {
        val accent = accentColor(isLight)
        val outline = if (isLight) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val track = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46f), dp(26f)).apply {
                marginStart = dp(10f)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(13f).toFloat()
                if (checked) {
                    setColor(accent)
                } else {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2f), outline)
                }
            }
        }

        val thumbSize = if (checked) dp(20f) else dp(14f)
        val thumb = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (checked) Color.WHITE else outline)
            }
            layoutParams = FrameLayout.LayoutParams(
                thumbSize,
                thumbSize,
                (if (checked) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
            ).apply {
                if (checked) marginEnd = dp(3f) else marginStart = dp(5f)
            }
            if (checked) {
                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_check)
                    setColorFilter(accent)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(13f), dp(13f), Gravity.CENTER)
                })
            }
        }
        track.addView(thumb)
        return track
    }

    private fun showLanguagePicker() {
        val codes = arrayOf("system", "en", "hi", "es", "ar")
        val labels = arrayOf(
            "System Default",
            context.getString(R.string.settings_lang_en),
            context.getString(R.string.settings_lang_hi),
            context.getString(R.string.settings_lang_es),
            context.getString(R.string.settings_lang_ar)
        )
        val selected = codes.indexOf(currentState.languageCode).coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.settings_language))
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                callbacks.onSelectLanguage(codes[which])
                dialog.dismiss()
            }
            .setNegativeButton(context.getString(R.string.action_cancel), null)
            .show()
    }

    private fun showOemGuideDialog(onConfirm: () -> Unit) {
        val guide = """
            Some smart TVs aggressively stop background apps. To keep FerrousTV reachable:

            • Xiaomi / Mi TV: Settings → Apps → Security → Autostart → Enable FerrousTV.
            • TCL TV: Safety Guard → Auto Launch Manager → Allow FerrousTV.
            • Hisense / VIDAA: Device Preferences → Energy Saver → Exclude FerrousTV from standby kill.
        """.trimIndent()
        AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.settings_background_sync))
            .setMessage(guide)
            .setPositiveButton(context.getString(R.string.action_confirm)) { _, _ -> onConfirm() }
            .setNegativeButton(context.getString(R.string.action_cancel), null)
            .show()
    }

    private fun languageLabel(code: String): String = when (code) {
        "en" -> context.getString(R.string.settings_lang_en)
        "hi" -> context.getString(R.string.settings_lang_hi)
        "es" -> context.getString(R.string.settings_lang_es)
        "ar" -> context.getString(R.string.settings_lang_ar)
        else -> "System Default"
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

    private fun primaryText(isLight: Boolean) = if (isLight) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
    private fun secondaryText(isLight: Boolean) = if (isLight) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
    private fun accentColor(isLight: Boolean) = if (isLight) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
    private fun borderColor(isLight: Boolean) = if (isLight) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
    private fun rowBackgroundColor(isLight: Boolean) = if (isLight) COLOR_ELEVATED_LIGHT else COLOR_ELEVATED_DARK

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        // Dimmed backdrop scrim token for overlay callers (#B3111B21)
        const val SCRIM_COLOR_HEX = "#B3111B21"
        val SCRIM_COLOR: Int = Color.parseColor(SCRIM_COLOR_HEX)

        private val COLOR_SURFACE_DARK = Color.parseColor("#111B21")
        private val COLOR_ELEVATED_DARK = Color.parseColor("#202C33")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")

        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_ELEVATED_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
    }
}
