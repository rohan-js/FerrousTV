package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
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
 * - Dimmed backdrop scrim (`#B3111B21`) behind a right-aligned drawer
 * - Pinned elevated header (`Settings` + Close button)
 * - Clipped `ScrollView` (`clipChildren = true`) so rows never overlap header
 * - Leading crisp VectorDrawable icons on every row
 * - Shared [FocusMemoryController.ToggleSwitchView] switches
 * - Themed 10-foot dialogs (zero system `AlertDialog.Builder` calls)
 */
class SettingsPanel @JvmOverloads constructor(
    context: Context,
    private val focusMemory: FocusMemoryController = FocusMemoryController(),
    private val callbacks: Callbacks
) : FrameLayout(context) {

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

    private val scrimView = View(context).apply {
        setBackgroundColor(SCRIM_COLOR)
        isClickable = true
        setOnClickListener { callbacks.onClose() }
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private val drawerContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = true
        clipToPadding = true
        layoutParams = LayoutParams(
            FocusMemoryController.dpToPxInt(context, DRAWER_WIDTH_DP),
            LayoutParams.MATCH_PARENT,
            Gravity.END
        )
    }

    private val pinnedHeader = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        elevation = FocusMemoryController.dpToPx(context, 4f)
        setPadding(
            FocusMemoryController.dpToPxInt(context, 22f),
            FocusMemoryController.dpToPxInt(context, 18f),
            FocusMemoryController.dpToPxInt(context, 22f),
            FocusMemoryController.dpToPxInt(context, 14f)
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private val headerDivider = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            FocusMemoryController.dpToPxInt(context, 1f)
        )
    }

    private val scrollView = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        clipChildren = true
        clipToPadding = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
    }

    private val listContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val padH = FocusMemoryController.dpToPxInt(context, 22f)
        val padV = FocusMemoryController.dpToPxInt(context, 14f)
        setPadding(padH, padV, padH, padV)
        clipChildren = false
        clipToPadding = false
    }

    private var currentState: State = State()
    private var firstRow: View? = null
    private val rowViews = mutableMapOf<Long, View>()
    private var lastFocusedRowId: Long? = null

    init {
        clipChildren = true
        clipToPadding = true
        addView(scrimView)
        drawerContainer.addView(pinnedHeader)
        drawerContainer.addView(headerDivider)
        scrollView.addView(listContainer)
        drawerContainer.addView(scrollView)
        addView(drawerContainer)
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

        val primary = primaryText(isLight)
        val secondary = secondaryText(isLight)
        val accent = accentColor(isLight)
        val border = borderColor(isLight)
        val rowBg = rowBackgroundColor(isLight)

        // Rebuild pinned elevated header
        pinnedHeader.removeAllViews()
        pinnedHeader.addView(TextView(context).apply {
            text = context.getString(R.string.settings_title)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(primary)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val closeBtn = FrameLayout(context).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = FocusMemoryController.createPillBackground(context, rowBg, border, 1f, accent)
            contentDescription = context.getString(R.string.media_close)
            layoutParams = LinearLayout.LayoutParams(dp(38f), dp(38f))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(primary)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
            })
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus, accentColor = accent)
                if (hasFocus) focusMemory.rememberFocus(FocusMemoryController.PaneId.SETTINGS, 99L)
            }
            setOnClickListener { callbacks.onClose() }
        }
        pinnedHeader.addView(closeBtn)

        listContainer.removeAllViews()
        firstRow = null
        rowViews.clear()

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

        val hideToggle = FocusMemoryController.createToggleSwitchView(
            context,
            state.hideNotificationPreview,
            isLight
        ) { next -> callbacks.onToggleHidePreview(next) }.apply {
            isFocusable = false
            isClickable = false
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(24f)).apply { marginStart = dp(10f) }
        }
        addSettingRow(
            id = 5L,
            iconRes = R.drawable.ic_nav_lock,
            title = "Hide Message Previews",
            subtitle = if (state.hideNotificationPreview) "Hide sender & message text" else "Show sender & preview",
            trailingView = hideToggle,
            isLight = isLight
        ) { callbacks.onToggleHidePreview(!state.hideNotificationPreview) }

        val syncToggle = FocusMemoryController.createToggleSwitchView(
            context,
            state.backgroundSyncEnabled,
            isLight
        ) { }.apply {
            isFocusable = false
            isClickable = false
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(24f)).apply { marginStart = dp(10f) }
        }
        addSettingRow(
            id = 6L,
            iconRes = R.drawable.ic_sync,
            title = context.getString(R.string.settings_background_sync),
            subtitle = if (state.backgroundSyncEnabled) "ON • RemoteMessaging Service" else "OFF • Battery friendly",
            trailingView = syncToggle,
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

        val groupCallToggle = FocusMemoryController.createToggleSwitchView(
            context,
            state.experimentalGroupCalls,
            isLight
        ) { }.apply {
            isFocusable = false
            isClickable = false
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(24f)).apply { marginStart = dp(10f) }
        }
        addSettingRow(
            id = 8L,
            iconRes = R.drawable.ic_video,
            title = "Experimental Group Calls",
            subtitle = if (state.experimentalGroupCalls) "Enabled (Experimental)" else "Off (Default)",
            trailingView = groupCallToggle,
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

        val demoToggle = FocusMemoryController.createToggleSwitchView(
            context,
            state.demoMode,
            isLight
        ) { }.apply {
            isFocusable = false
            isClickable = false
            layoutParams = LinearLayout.LayoutParams(dp(44f), dp(24f)).apply { marginStart = dp(10f) }
        }
        addSettingRow(
            id = 10L,
            iconRes = R.drawable.ic_nav_chat,
            title = "Demo Mode",
            subtitle = if (state.demoMode) "ON • Showing sample chats" else "OFF • Live WhatsApp connection",
            trailingView = demoToggle,
            isLight = isLight
        ) { onToggleDemoMode?.invoke() }

        addSettingRow(
            id = 11L,
            iconRes = R.drawable.ic_close,
            title = "Unlink / Sign Out",
            subtitle = "Remove linked WhatsApp account from this TV",
            trailingView = null,
            isLight = isLight,
            isDestructive = true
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
        drawerContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            setColor(surface)
            setStroke(dp(1f), border)
        }
        drawerContainer.elevation = dp(12f).toFloat()
        pinnedHeader.setBackgroundColor(surface)
        headerDivider.setBackgroundColor(border)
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
        isDestructive: Boolean = false,
        onClick: () -> Unit
    ) {
        val accent = accentColor(isLight)
        val iconTint = if (isDestructive) dangerColor(isLight) else accent
        val primary = if (isDestructive) dangerColor(isLight) else primaryText(isLight)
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
            background = FocusMemoryController.createInsetFocusDrawable(
                context = context,
                fillColor = bgColor,
                strokeColor = border,
                cornerRadiusDp = 12f,
                focusStrokeColor = if (isDestructive) iconTint else accent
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
                    setColor(Color.argb(28, Color.red(iconTint), Color.green(iconTint), Color.blue(iconTint)))
                }
                layoutParams = LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                    marginEnd = dp(12f)
                }
                addView(ImageView(context).apply {
                    setImageResource(iconRes)
                    setColorFilter(iconTint)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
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
                FocusMemoryController.applyFocusAnimation(v, hasFocus, accentColor = accent)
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

    private fun showLanguagePicker() {
        val codes = listOf("system", "en", "hi", "es", "ar")
        val labels = listOf(
            "System Default",
            context.getString(R.string.settings_lang_en),
            context.getString(R.string.settings_lang_hi),
            context.getString(R.string.settings_lang_es),
            context.getString(R.string.settings_lang_ar)
        )
        val selected = codes.indexOf(currentState.languageCode).coerceAtLeast(0)
        FocusMemoryController.showChoiceDialog(
            context = context,
            title = context.getString(R.string.settings_language),
            items = labels,
            selectedIndex = selected,
            isLightTheme = currentState.isLightTheme
        ) { which ->
            callbacks.onSelectLanguage(codes[which])
        }
    }

    private fun showOemGuideDialog(onConfirm: () -> Unit) {
        val guide = """
            Some smart TVs aggressively stop background apps. To keep FerrousTV reachable:

            • Xiaomi / Mi TV: Settings → Apps → Security → Autostart → Enable FerrousTV.
            • TCL TV: Safety Guard → Auto Launch Manager → Allow FerrousTV.
            • Hisense / VIDAA: Device Preferences → Energy Saver → Exclude FerrousTV from standby kill.
        """.trimIndent()
        FocusMemoryController.showConfirmDialog(
            context = context,
            title = context.getString(R.string.settings_background_sync),
            message = guide,
            confirmLabel = context.getString(R.string.action_confirm),
            cancelLabel = context.getString(R.string.action_cancel),
            isLightTheme = currentState.isLightTheme,
            onConfirm = onConfirm
        )
    }

    private fun languageLabel(code: String): String = when (code) {
        "en" -> context.getString(R.string.settings_lang_en)
        "hi" -> context.getString(R.string.settings_lang_hi)
        "es" -> context.getString(R.string.settings_lang_es)
        "ar" -> context.getString(R.string.settings_lang_ar)
        else -> "System Default"
    }

    private fun primaryText(isLight: Boolean) = if (isLight) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
    private fun secondaryText(isLight: Boolean) = if (isLight) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
    private fun accentColor(isLight: Boolean) = if (isLight) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
    private fun dangerColor(isLight: Boolean) = if (isLight) COLOR_DANGER_LIGHT else COLOR_DANGER_DARK
    private fun borderColor(isLight: Boolean) = if (isLight) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
    private fun rowBackgroundColor(isLight: Boolean) = if (isLight) COLOR_ELEVATED_LIGHT else COLOR_ELEVATED_DARK

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        private const val DRAWER_WIDTH_DP = 520f
        const val SCRIM_COLOR_HEX = "#B3111B21"
        val SCRIM_COLOR: Int = Color.parseColor(SCRIM_COLOR_HEX)

        private val COLOR_SURFACE_DARK = Color.parseColor("#111B21")
        private val COLOR_ELEVATED_DARK = Color.parseColor("#202C33")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_DANGER_DARK = Color.parseColor("#EA4335")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")

        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_ELEVATED_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_DANGER_LIGHT = Color.parseColor("#EA0038")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
    }
}
