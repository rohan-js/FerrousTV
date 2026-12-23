package dev.ferroustv.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import dev.ferroustv.app.R

/**
 * Stitch Screen 5: Full two-pane Calls view replacing the middle + right panes
 * when the Calls rail tab is active.
 * - Middle column (296dp): "Calls" header, All/Missed filter pills, "Create call link" card,
 *   scrollable call history rows with vector direction arrows and trailing call/video icons.
 * - Right pane (weight=1): WhatsApp doodle wallpaper + centered 24dp rounded caller card
 *   with 104dp emerald-ringed avatar, "End-to-end encrypted", big Voice Call / Video Call pills,
 *   and a RECENT ACTIVITY sub-card.
 */
class CallsPanelView(
    context: Context,
    private val onStartCall: (name: String, isVideo: Boolean) -> Unit,
    private val onCreateCallLink: () -> Unit = {}
) : LinearLayout(context) {

    enum class CallDirection { RECEIVED, MISSED, MADE }

    data class CallEntry(
        val id: String,
        val name: String,
        val initials: String,
        val avatarColor: Int,
        val timestamp: String,
        val direction: CallDirection,
        val isVideo: Boolean,
        val detail: String,
        val recentActivity: List<Pair<String, String>>
    )

    private var isLightTheme = false
    private var showMissedOnly = false
    private var entries: List<CallEntry> = emptyList()
    private var selectedEntry: CallEntry? = null
    private val rowBackgrounds = mutableMapOf<String, GradientDrawable>()

    // Middle column views
    private val middlePane: LinearLayout
    private val headerTitle: TextView
    private val allPill: TextView
    private val missedPill: TextView
    private val createLinkCard: LinearLayout
    private val createLinkIcon: ImageView
    private val createLinkIconBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val createLinkTitle: TextView
    private val createLinkSub: TextView
    private val recentLabel: TextView
    private val callListContainer: LinearLayout
    private val paneDivider: View

    // Right pane views
    private val rightPane: FrameLayout
    private val detailCard: LinearLayout
    private val detailCardBg = GradientDrawable()
    private val avatarRingFrame: FrameLayout
    private val emptyCallIcon: ImageView
    private val emptyCallIconBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val detailAvatarRing = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val detailAvatarCircle = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val detailAvatarText: TextView
    private val detailName: TextView
    private val encryptedRow: LinearLayout
    private val lockIcon: ImageView
    private val encryptedText: TextView
    private val actionsRow: LinearLayout
    private val voiceBtn: LinearLayout
    private val voiceBtnIcon: ImageView
    private val voiceBtnText: TextView
    private val videoBtn: LinearLayout
    private val videoBtnIcon: ImageView
    private val videoBtnText: TextView
    private val activityCard: LinearLayout
    private val activityCardBg = GradientDrawable()
    private val activityHeader: TextView
    private val activityRowsContainer: LinearLayout

    init {
        orientation = HORIZONTAL
        clipChildren = false
        clipToPadding = false
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        // ===== Middle Column (296dp) =====
        middlePane = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(dp(296f), ViewGroup.LayoutParams.MATCH_PARENT)
        }

        headerTitle = TextView(context).apply {
            text = context.getString(R.string.nav_calls)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(18f), dp(18f), dp(18f), dp(12f))
        }
        middlePane.addView(headerTitle)

        // All / Missed filter pills
        val filterRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16f), dp(4f), dp(16f), dp(12f))
        }
        allPill = buildFilterPill(context.getString(R.string.chip_all)) {
            if (showMissedOnly) {
                showMissedOnly = false
                renderFilterPills()
                rebuildCallList()
            }
        }
        missedPill = buildFilterPill("Missed") {
            if (!showMissedOnly) {
                showMissedOnly = true
                renderFilterPills()
                rebuildCallList()
            }
        }
        (missedPill.layoutParams as LayoutParams).marginStart = dp(8f)
        filterRow.addView(allPill)
        filterRow.addView(missedPill)
        middlePane.addView(filterRow)

        // "Create call link" card
        createLinkCard = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(12f)
                marginEnd = dp(12f)
                bottomMargin = dp(12f)
            }
            setOnClickListener { onCreateCallLink() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        createLinkIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_link)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createLinkIconBg
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
            layoutParams = LayoutParams(dp(44f), dp(44f)).apply { marginEnd = dp(12f) }
        }
        val linkTextCol = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        createLinkTitle = TextView(context).apply {
            text = "Create call link"
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
        }
        createLinkSub = TextView(context).apply {
            text = "Share a link for your TV call"
            textSize = 12f
        }
        linkTextCol.addView(createLinkTitle)
        linkTextCol.addView(createLinkSub)
        createLinkCard.addView(createLinkIcon)
        createLinkCard.addView(linkTextCol)
        middlePane.addView(createLinkCard)

        recentLabel = TextView(context).apply {
            text = "RECENT"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(18f), dp(4f), dp(18f), dp(6f))
        }
        middlePane.addView(recentLabel)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        callListContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        scroll.addView(callListContainer)
        middlePane.addView(scroll)

        paneDivider = View(context).apply {
            layoutParams = LayoutParams(dp(1f), ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // ===== Right Pane (Detail Card over Doodle Wallpaper) =====
        rightPane = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(dp(24f), dp(24f), dp(24f), dp(24f))
        }

        detailCardBg.cornerRadius = dp(24f).toFloat()
        detailCard = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            background = detailCardBg
            elevation = dp(4f).toFloat()
            setPadding(dp(36f), dp(32f), dp(36f), dp(28f))
            layoutParams = FrameLayout.LayoutParams(
                dp(460f),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        // Calm icon shown only when call history is empty
        emptyCallIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_call)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = emptyCallIconBg
            setPadding(dp(18f), dp(18f), dp(18f), dp(18f))
            visibility = View.GONE
            layoutParams = LayoutParams(dp(64f), dp(64f)).apply {
                bottomMargin = dp(16f)
            }
        }
        detailCard.addView(emptyCallIcon)

        // 104dp emerald-ringed avatar
        avatarRingFrame = FrameLayout(context).apply {
            background = detailAvatarRing
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
            layoutParams = LayoutParams(dp(104f), dp(104f)).apply {
                bottomMargin = dp(16f)
            }
        }
        detailAvatarText = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 32f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = detailAvatarCircle
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        avatarRingFrame.addView(detailAvatarText)
        detailCard.addView(avatarRingFrame)

        detailName = TextView(context).apply {
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        detailCard.addView(detailName)

        encryptedRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6f)
                bottomMargin = dp(22f)
            }
        }
        lockIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_nav_lock)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(dp(13f), dp(13f)).apply { marginEnd = dp(6f) }
        }
        encryptedText = TextView(context).apply {
            text = "End-to-end encrypted"
            textSize = 12.5f
        }
        encryptedRow.addView(lockIcon)
        encryptedRow.addView(encryptedText)
        detailCard.addView(encryptedRow)

        // Big Voice Call + Video Call pill buttons
        actionsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(22f)
            }
        }
        val voiceTriple = buildActionPill(R.drawable.ic_nav_call, "Voice Call") {
            selectedEntry?.let { onStartCall(it.name, false) }
        }
        voiceBtn = voiceTriple.first
        voiceBtnIcon = voiceTriple.second
        voiceBtnText = voiceTriple.third

        val videoTriple = buildActionPill(R.drawable.ic_video, "Video Call") {
            selectedEntry?.let { onStartCall(it.name, true) }
        }
        videoBtn = videoTriple.first
        videoBtnIcon = videoTriple.second
        videoBtnText = videoTriple.third
        (videoBtn.layoutParams as LayoutParams).marginStart = dp(12f)

        actionsRow.addView(voiceBtn)
        actionsRow.addView(videoBtn)
        detailCard.addView(actionsRow)

        // RECENT ACTIVITY sub-card
        activityCardBg.cornerRadius = dp(14f).toFloat()
        activityCard = LinearLayout(context).apply {
            orientation = VERTICAL
            background = activityCardBg
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        activityHeader = TextView(context).apply {
            text = "RECENT ACTIVITY"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10f)
            }
        }
        activityRowsContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        activityCard.addView(activityHeader)
        activityCard.addView(activityRowsContainer)
        detailCard.addView(activityCard)

        val detailScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val detailScrollContent = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        detailScrollContent.addView(detailCard)
        detailScroll.addView(detailScrollContent)
        rightPane.addView(detailScroll)

        addView(middlePane)
        addView(paneDivider)
        addView(rightPane)

        applyTheme(false)
    }

    fun applyTheme(isLight: Boolean) {
        isLightTheme = isLight
        val panelColor = if (isLight) COLOR_PANEL_LIGHT else COLOR_PANEL_DARK
        val cardColor = if (isLight) COLOR_PANEL_LIGHT else COLOR_SURFACE_DARK
        val subSurface = if (isLight) COLOR_SURFACE_LIGHT else COLOR_SUBSURFACE_DARK
        val primaryText = if (isLight) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLight) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accent = if (isLight) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val focusRing = if (isLight) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val hairline = if (isLight) COLOR_HAIRLINE_LIGHT else COLOR_HAIRLINE_DARK

        middlePane.setBackgroundColor(panelColor)
        paneDivider.setBackgroundColor(hairline)
        headerTitle.setTextColor(primaryText)
        recentLabel.setTextColor(secondaryText)

        val focusStrokePx = dp(2f)
        val createLinkBg = FocusMemoryController.createFocusableBackground(
            context,
            subSurface,
            14f
        ).apply { setStroke(dp(1f), hairline) }
        createLinkCard.background = wrapWithStrokeInset(createLinkBg, focusStrokePx)
        createLinkCard.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                createLinkBg.setStroke(focusStrokePx, focusRing)
            } else {
                createLinkBg.setStroke(dp(1f), hairline)
            }
            FocusMemoryController.applyFocusAnimation(v, hasFocus)
        }
        createLinkIconBg.setColor(accent)
        ImageViewCompat.setImageTintList(
            createLinkIcon,
            ColorStateList.valueOf(if (isLight) Color.WHITE else COLOR_WALLPAPER_DARK)
        )
        createLinkTitle.setTextColor(primaryText)
        createLinkSub.setTextColor(secondaryText)

        rightPane.background = FocusMemoryController.createDoodleBackground(context, isLight)
        detailCardBg.setColor(cardColor)
        detailCardBg.setStroke(dp(1f), hairline)

        detailAvatarRing.setColor(Color.TRANSPARENT)
        detailAvatarRing.setStroke(dp(3f), accent)
        emptyCallIconBg.setColor(
            Color.argb(38, Color.red(accent), Color.green(accent), Color.blue(accent))
        )
        ImageViewCompat.setImageTintList(emptyCallIcon, ColorStateList.valueOf(accent))
        detailName.setTextColor(primaryText)
        encryptedText.setTextColor(secondaryText)
        ImageViewCompat.setImageTintList(lockIcon, ColorStateList.valueOf(accent))

        // Voice button: filled emerald pill; Video button: tonal surface pill
        voiceBtn.background = FocusMemoryController.createPillBackground(
            context, accent, Color.TRANSPARENT, 0f, focusRing
        )
        val voiceFg = if (isLight) Color.WHITE else COLOR_WALLPAPER_DARK
        ImageViewCompat.setImageTintList(voiceBtnIcon, ColorStateList.valueOf(voiceFg))
        voiceBtnText.setTextColor(voiceFg)

        videoBtn.background = FocusMemoryController.createPillBackground(
            context,
            Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)),
            accent,
            1f,
            focusRing
        )
        ImageViewCompat.setImageTintList(videoBtnIcon, ColorStateList.valueOf(accent))
        videoBtnText.setTextColor(accent)

        activityCardBg.setColor(subSurface)
        activityCardBg.setStroke(dp(1f), hairline)
        activityHeader.setTextColor(secondaryText)

        renderFilterPills()
        rebuildCallList()
        renderDetailCard()
    }

    private fun buildFilterPill(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            gravity = Gravity.CENTER
            setPadding(dp(16f), dp(7f), dp(16f), dp(7f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }

    private fun renderFilterPills() {
        val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val focusRing = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val secondary = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val hairline = if (isLightTheme) COLOR_HAIRLINE_LIGHT else COLOR_HAIRLINE_DARK
        val activeFill = Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)) // ~18%

        fun style(view: TextView, active: Boolean) {
            view.background = FocusMemoryController.createPillBackground(
                context,
                fillColor = if (active) activeFill else Color.TRANSPARENT,
                strokeColor = if (active) accent else hairline,
                strokeWidthDp = 1f,
                focusedStrokeColor = focusRing
            )
            view.setTextColor(if (active) accent else secondary)
        }
        style(allPill, !showMissedOnly)
        style(missedPill, showMissedOnly)
    }

    fun setCalls(items: List<CallEntry>) {
        entries = items
        selectedEntry = if (entries.isNotEmpty()) {
            entries.firstOrNull { it.id == selectedEntry?.id } ?: entries.first()
        } else {
            null
        }
        rebuildCallList()
        renderDetailCard()
    }

    private fun rebuildCallList() {
        val hadFocus = callListContainer.hasFocus()
        val focusedIndex = if (hadFocus) {
            (0 until callListContainer.childCount).firstOrNull { callListContainer.getChildAt(it).hasFocus() } ?: -1
        } else {
            -1
        }
        val focusedId = if (focusedIndex >= 0) {
            callListContainer.getChildAt(focusedIndex)?.tag as? String
        } else {
            null
        }
        callListContainer.removeAllViews()
        rowBackgrounds.clear()
        val filtered = if (showMissedOnly) {
            entries.filter { it.direction == CallDirection.MISSED }
        } else {
            entries
        }
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val receivedColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val dangerColor = if (isLightTheme) COLOR_DANGER_LIGHT else COLOR_DANGER
        val activeFill = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_ACTIVE_ROW_DARK
        val focusRing = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING

        val focusStrokePx = dp(2f)
        if (filtered.isEmpty()) {
            val emptyView = TextView(context).apply {
                text = if (showMissedOnly && entries.isNotEmpty()) {
                    "No missed calls"
                } else {
                    "No calls yet\nYour WhatsApp call history will appear here."
                }
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(secondaryText)
                setLineSpacing(dp(3f).toFloat(), 1f)
                setPadding(dp(16f), dp(28f), dp(16f), dp(28f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            callListContainer.addView(emptyView)
            return
        }
        filtered.forEach { entry ->
            val isSelected = entry.id == selectedEntry?.id
            val rowBg = FocusMemoryController.createFocusableBackground(
                context,
                if (isSelected) activeFill else Color.TRANSPARENT,
                10f
            )
            rowBackgrounds[entry.id] = rowBg
            val row = LinearLayout(context).apply {
                tag = entry.id
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                clipChildren = false
                clipToPadding = false
                background = wrapWithStrokeInset(rowBg, focusStrokePx)
                setPadding(dp(10f), dp(9f), dp(10f), dp(9f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(2f)
                }
            }

            // 46dp avatar
            val avatar = TextView(context).apply {
                text = entry.initials
                gravity = Gravity.CENTER
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(entry.avatarColor)
                }
                layoutParams = LayoutParams(dp(46f), dp(46f)).apply { marginEnd = dp(12f) }
            }

            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameView = TextView(context).apply {
                text = entry.name
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(if (entry.direction == CallDirection.MISSED) dangerColor else primaryText)
            }
            val metaRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2f) }
            }
            val dirRes = when (entry.direction) {
                CallDirection.RECEIVED -> R.drawable.ic_call_received
                CallDirection.MISSED -> R.drawable.ic_call_missed
                CallDirection.MADE -> R.drawable.ic_call_made
            }
            val dirColor = when (entry.direction) {
                CallDirection.RECEIVED -> receivedColor
                CallDirection.MISSED -> dangerColor
                CallDirection.MADE -> accent
            }
            val dirIcon = ImageView(context).apply {
                setImageResource(dirRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LayoutParams(dp(14f), dp(14f)).apply { marginEnd = dp(5f) }
            }
            ImageViewCompat.setImageTintList(dirIcon, ColorStateList.valueOf(dirColor))
            val timeView = TextView(context).apply {
                text = entry.timestamp
                textSize = 12f
                fontFeatureSettings = "tnum"
                setTextColor(secondaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            metaRow.addView(dirIcon)
            metaRow.addView(timeView)
            textCol.addView(nameView)
            textCol.addView(metaRow)

            val trailingIcon = ImageView(context).apply {
                setImageResource(if (entry.isVideo) R.drawable.ic_video else R.drawable.ic_nav_call)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LayoutParams(dp(20f), dp(20f)).apply { marginStart = dp(8f) }
            }
            ImageViewCompat.setImageTintList(trailingIcon, ColorStateList.valueOf(accent))

            row.addView(avatar)
            row.addView(textCol)
            row.addView(trailingIcon)

            row.setOnClickListener {
                selectedEntry = entry
                rebuildCallList()
                renderDetailCard()
            }
            row.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    val prevId = selectedEntry?.id
                    if (prevId != null && prevId != entry.id) {
                        rowBackgrounds[prevId]?.setColor(Color.TRANSPARENT)
                    }
                    selectedEntry = entry
                    renderDetailCard()
                }
                rowBg.setColor(if (hasFocus || entry.id == selectedEntry?.id) activeFill else Color.TRANSPARENT)
                rowBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) focusRing else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }

            callListContainer.addView(row)
        }
        if (hadFocus && callListContainer.childCount > 0) {
            val matchIdx = if (focusedId != null) {
                (0 until callListContainer.childCount).firstOrNull { callListContainer.getChildAt(it).tag == focusedId }
            } else {
                null
            }
            val targetIdx = (matchIdx ?: focusedIndex).coerceIn(0, callListContainer.childCount - 1)
            val target = callListContainer.getChildAt(targetIdx)
            target?.post { target.requestFocus() }
        }
    }

    private fun renderDetailCard() {
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val dangerColor = if (isLightTheme) COLOR_DANGER_LIGHT else COLOR_DANGER
        val entry = selectedEntry

        if (entry == null) {
            emptyCallIcon.visibility = View.VISIBLE
            avatarRingFrame.visibility = View.GONE
            actionsRow.visibility = View.GONE
            activityCard.visibility = View.GONE
            detailName.text = "Ready for TV voice & video calls"
            detailName.textSize = 20f
            encryptedRow.visibility = View.VISIBLE
            (encryptedRow.layoutParams as LayoutParams).bottomMargin = 0
            activityRowsContainer.removeAllViews()
            return
        }

        emptyCallIcon.visibility = View.GONE
        avatarRingFrame.visibility = View.VISIBLE
        actionsRow.visibility = View.VISIBLE
        activityCard.visibility = View.VISIBLE
        detailName.textSize = 24f
        (encryptedRow.layoutParams as LayoutParams).bottomMargin = dp(22f)

        detailAvatarCircle.setColor(entry.avatarColor)
        detailAvatarText.text = entry.initials
        detailName.text = entry.name

        activityRowsContainer.removeAllViews()
        entry.recentActivity.forEachIndexed { idx, (time, summary) ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(8f)
                }
            }
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (summary.startsWith("Missed")) dangerColor else accent)
                }
                layoutParams = LayoutParams(dp(7f), dp(7f)).apply { marginEnd = dp(10f) }
            }
            val summaryView = TextView(context).apply {
                text = summary
                textSize = 13f
                setTextColor(if (summary.startsWith("Missed")) dangerColor else primaryText)
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val timeView = TextView(context).apply {
                text = time
                textSize = 11.5f
                fontFeatureSettings = "tnum"
                setTextColor(secondaryText)
            }
            row.addView(dot)
            row.addView(summaryView)
            row.addView(timeView)
            activityRowsContainer.addView(row)
        }
    }

    private fun buildActionPill(
        iconRes: Int,
        label: String,
        onClick: () -> Unit
    ): Triple<LinearLayout, ImageView, TextView> {
        val icon = ImageView(context).apply {
            setImageResource(iconRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(dp(18f), dp(18f)).apply { marginEnd = dp(8f) }
        }
        val text = TextView(context).apply {
            this.text = label
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
        }
        val pill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(24f), dp(12f), dp(24f), dp(12f))
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(icon)
            addView(text)
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        return Triple(pill, icon, text)
    }

    private fun wrapWithStrokeInset(drawable: GradientDrawable, strokePx: Int): LayerDrawable {
        val inset = (strokePx / 2).coerceAtLeast(1)
        return LayerDrawable(arrayOf<Drawable>(drawable)).apply {
            setLayerInset(0, inset, inset, inset, inset)
        }
    }

    private fun dp(value: Float): Int = FocusMemoryController.dpToPxInt(context, value)

    companion object {
        private val COLOR_WALLPAPER_DARK = Color.parseColor("#0B141A")
        private val COLOR_PANEL_DARK = Color.parseColor("#111B21")
        private val COLOR_SURFACE_DARK = Color.parseColor("#202C33")
        private val COLOR_SUBSURFACE_DARK = Color.parseColor("#182229")
        private val COLOR_ACTIVE_ROW_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_FOCUS_RING = Color.parseColor("#25D366")
        private val COLOR_DANGER = Color.parseColor("#EA4335")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")
        private val COLOR_HAIRLINE_DARK = Color.parseColor("#222D34")

        private val COLOR_PANEL_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_SURFACE_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_DANGER_LIGHT = Color.parseColor("#C5221F")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
        private val COLOR_HAIRLINE_LIGHT = Color.parseColor("#DCE2E6")
    }
}
