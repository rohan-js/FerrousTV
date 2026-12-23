package dev.ferroustv.app.ui

import android.app.AlertDialog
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
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.ImageViewCompat
import dev.ferroustv.app.R

/**
 * Stitch Screen 6: Full two-pane Updates (Status & Channels) view replacing
 * the middle + right panes when the Updates rail tab is active.
 * - Middle column (296dp): "Updates" header, "My Status" row with emerald ic_add badge,
 *   "RECENT UPDATES" (#25D366 unviewed / #8696A0 viewed rings), and "CHANNELS" section
 *   (ic_tv_channel emerald badge + unread pill).
 * - Right pane (weight=1): doodle wallpaper + centered Status Viewer card (20dp radius)
 *   with 3-segment top progress bar, author pill + ic_pause button, clean vector-gradient
 *   artwork canvas (zero PNGs), caption, and bottom reply pill + circular emerald ic_send.
 */
class UpdatesPanelView(
    context: Context,
    private val onSendReply: (author: String, replyText: String) -> Unit = { _, _ -> },
    private val onChannelClick: (ChannelEntry) -> Unit = {}
) : LinearLayout(context) {

    data class StatusEntry(
        val id: String,
        val author: String,
        val initials: String,
        val avatarColor: Int,
        val timestamp: String,
        val isViewed: Boolean,
        val caption: String,
        val headline: String,
        val gradientStart: Int,
        val gradientEnd: Int,
        val activeSegment: Int = 1
    )

    data class ChannelEntry(
        val id: String,
        val name: String,
        val snippet: String,
        val unreadCount: Int
    )

    private var isLightTheme = false
    private var isPaused = false

    private var statuses: List<StatusEntry> = emptyList()
    private var channels: List<ChannelEntry> = emptyList()
    private var selectedStatus: StatusEntry? = null
    private val statusRowBackgrounds = mutableMapOf<String, GradientDrawable>()

    // Middle pane views
    private val middlePane: LinearLayout
    private val headerTitle: TextView
    private val myStatusRow: LinearLayout
    private val myStatusAvatarBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val myStatusAddBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val myStatusAddIcon: ImageView
    private val myStatusTitle: TextView
    private val myStatusSub: TextView
    private val recentLabel: TextView
    private val statusListContainer: LinearLayout
    private val channelsLabel: TextView
    private val channelsContainer: LinearLayout
    private val paneDivider: View

    // Right pane Status Viewer views
    private val rightPane: FrameLayout
    private val viewerCard: LinearLayout
    private val viewerCardBg = GradientDrawable()
    private val artworkFrame: FrameLayout
    private val artworkGradientBg = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(Color.parseColor("#0B3B32"), Color.parseColor("#0F1E26"))
    )
    private val topOverlay: LinearLayout
    private val segmentViews = mutableListOf<View>()
    private val authorPillBg = GradientDrawable().apply { cornerRadius = dp(999f).toFloat() }
    private val authorAvatarCircle = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val authorAvatarText: TextView
    private val authorNameView: TextView
    private val authorTimeView: TextView
    private val pauseBtn: ImageView
    private val pauseBtnBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val artHeadline: TextView
    private val captionView: TextView
    private val replyRow: LinearLayout
    private val replyPill: TextView
    private val sendBtn: FrameLayout
    private val sendBtnBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val sendIcon: ImageView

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
            text = "Updates"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(18f), dp(18f), dp(18f), dp(10f))
        }
        middlePane.addView(headerTitle)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scrollBody = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(8f), 0, dp(8f))
        }

        // "My Status" row with emerald ic_add badge
        myStatusRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            clipChildren = false
            clipToPadding = false
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8f)
                marginEnd = dp(8f)
                bottomMargin = dp(8f)
            }
        }
        val myAvatarFrame = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(dp(48f), dp(48f)).apply { marginEnd = dp(12f) }
        }
        val myAvatarText = TextView(context).apply {
            text = "ME"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = myStatusAvatarBg
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        myStatusAddIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_add)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = myStatusAddBg
            setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
            layoutParams = FrameLayout.LayoutParams(
                dp(20f), dp(20f), Gravity.BOTTOM or Gravity.END
            )
        }
        myAvatarFrame.addView(myAvatarText)
        myAvatarFrame.addView(myStatusAddIcon)

        val myTextCol = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        myStatusTitle = TextView(context).apply {
            text = "My Status"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        myStatusSub = TextView(context).apply {
            text = "Tap to add status update"
            textSize = 12f
        }
        myTextCol.addView(myStatusTitle)
        myTextCol.addView(myStatusSub)
        myStatusRow.addView(myAvatarFrame)
        myStatusRow.addView(myTextCol)
        myStatusRow.setOnClickListener {
            Toast.makeText(
                context,
                "Status posting from TV is coming soon. Use your phone to share a new status.",
                Toast.LENGTH_SHORT
            ).show()
        }
        scrollBody.addView(myStatusRow)

        // RECENT UPDATES section
        recentLabel = TextView(context).apply {
            text = "RECENT UPDATES"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(18f), dp(8f), dp(18f), dp(2f))
        }
        scrollBody.addView(recentLabel)

        statusListContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        scrollBody.addView(statusListContainer)

        // CHANNELS section
        channelsLabel = TextView(context).apply {
            text = "CHANNELS"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(18f), dp(10f), dp(18f), dp(2f))
        }
        scrollBody.addView(channelsLabel)

        channelsContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        scrollBody.addView(channelsContainer)

        scroll.addView(scrollBody)
        middlePane.addView(scroll)

        paneDivider = View(context).apply {
            layoutParams = LayoutParams(dp(1f), ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // ===== Right Pane (Centered Status Viewer Card over Doodle Wallpaper) =====
        rightPane = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setPadding(dp(24f), dp(20f), dp(24f), dp(20f))
        }

        viewerCardBg.cornerRadius = dp(20f).toFloat()
        val maxViewerHeightPx = dp(460f)
        viewerCard = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val hMode = MeasureSpec.getMode(heightMeasureSpec)
                val hSize = MeasureSpec.getSize(heightMeasureSpec)
                val clampedH = if (hMode != MeasureSpec.UNSPECIFIED && hSize > maxViewerHeightPx) {
                    MeasureSpec.makeMeasureSpec(maxViewerHeightPx, hMode)
                } else {
                    heightMeasureSpec
                }
                super.onMeasure(widthMeasureSpec, clampedH)
            }
        }.apply {
            orientation = VERTICAL
            background = viewerCardBg
            elevation = dp(6f).toFloat()
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                dp(460f),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }

        artworkGradientBg.cornerRadius = dp(20f).toFloat()
        artworkFrame = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            background = artworkGradientBg
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // Subtle decorative translucent vector circle accents (zero PNGs)
        val decoCircle1 = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(26, 37, 211, 102))
            }
            layoutParams = FrameLayout.LayoutParams(dp(220f), dp(220f), Gravity.TOP or Gravity.END).apply {
                topMargin = -dp(60f)
                marginEnd = -dp(50f)
            }
        }
        val decoCircle2 = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(20, 83, 189, 235))
            }
            layoutParams = FrameLayout.LayoutParams(dp(170f), dp(170f), Gravity.BOTTOM or Gravity.START).apply {
                bottomMargin = -dp(40f)
                marginStart = -dp(40f)
            }
        }
        artworkFrame.addView(decoCircle1)
        artworkFrame.addView(decoCircle2)

        // Top overlay: 3-segment progress bar + author pill + pause button
        topOverlay = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(16f), dp(14f), dp(16f), dp(10f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val segmentsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(3f)
            ).apply { bottomMargin = dp(12f) }
        }
        for (i in 0 until 3) {
            val seg = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(2f).toFloat()
                }
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i > 0) marginStart = dp(4f)
                }
            }
            segmentViews.add(seg)
            segmentsRow.addView(seg)
        }
        topOverlay.addView(segmentsRow)

        val authorRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        authorPillBg.setColor(Color.argb(120, 11, 20, 26))
        val authorPill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = authorPillBg
            setPadding(dp(6f), dp(5f), dp(14f), dp(5f))
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        authorAvatarText = TextView(context).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = authorAvatarCircle
            layoutParams = LayoutParams(dp(28f), dp(28f)).apply { marginEnd = dp(8f) }
        }
        val authorTextCol = LinearLayout(context).apply { orientation = VERTICAL }
        authorNameView = TextView(context).apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E9EDEF"))
        }
        authorTimeView = TextView(context).apply {
            textSize = 10.5f
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor("#C2CFD6"))
        }
        authorTextCol.addView(authorNameView)
        authorTextCol.addView(authorTimeView)
        authorPill.addView(authorAvatarText)
        authorPill.addView(authorTextCol)

        val spacer = View(context).apply { layoutParams = LayoutParams(0, 1, 1f) }

        val focusStrokePx = dp(2f)
        pauseBtnBg.setColor(Color.argb(120, 11, 20, 26))
        pauseBtn = ImageView(context).apply {
            setImageResource(R.drawable.ic_pause)
            contentDescription = context.getString(R.string.media_pause)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = wrapWithStrokeInset(pauseBtnBg, focusStrokePx)
            visibility = View.GONE
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
            layoutParams = LayoutParams(dp(36f), dp(36f))
            setOnClickListener {
                isPaused = !isPaused
                setImageResource(if (isPaused) R.drawable.ic_play else R.drawable.ic_pause)
                contentDescription = context.getString(if (isPaused) R.string.media_play else R.string.media_pause)
            }
            setOnFocusChangeListener { v, hasFocus ->
                pauseBtnBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) COLOR_FOCUS_RING else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        ImageViewCompat.setImageTintList(pauseBtn, ColorStateList.valueOf(Color.WHITE))

        authorRow.addView(authorPill)
        authorRow.addView(spacer)
        authorRow.addView(pauseBtn)
        topOverlay.addView(authorRow)
        artworkFrame.addView(topOverlay)

        // Centered headline + caption inside clean vector-gradient artwork canvas
        val centerTextCol = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28f), dp(24f), dp(28f), dp(24f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        artHeadline = TextView(context).apply {
            textSize = 30f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E9EDEF"))
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }
        captionView = TextView(context).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#D5E0E5"))
            gravity = Gravity.CENTER
            maxWidth = dp(340f)
        }
        centerTextCol.addView(artHeadline)
        centerTextCol.addView(captionView)
        artworkFrame.addView(centerTextCol)

        // Bottom reply pill + circular emerald ic_send button
        replyRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        replyPill = TextView(context).apply {
            text = "Reply to status..."
            textSize = 13.5f
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setPadding(dp(16f), dp(10f), dp(16f), dp(10f))
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(10f)
            }
            setOnClickListener { selectedStatus?.let { showReplyDialog(it) } }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        sendBtn = FrameLayout(context).apply {
            background = wrapWithStrokeInset(sendBtnBg, focusStrokePx)
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            layoutParams = LayoutParams(dp(42f), dp(42f))
            contentDescription = context.getString(R.string.composer_send)
            setOnClickListener { selectedStatus?.let { showReplyDialog(it) } }
            setOnFocusChangeListener { v, hasFocus ->
                val sendRing = if (isLightTheme) Color.WHITE else COLOR_FOCUS_RING
                sendBtnBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) sendRing else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        sendIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_send)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(20f), dp(20f), Gravity.CENTER)
        }
        sendBtn.addView(sendIcon)
        replyRow.addView(replyPill)
        replyRow.addView(sendBtn)

        viewerCard.addView(artworkFrame)
        viewerCard.addView(replyRow)
        rightPane.addView(viewerCard)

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
        channelsLabel.setTextColor(secondaryText)

        myStatusAvatarBg.setColor(Color.parseColor("#3B4A54"))
        myStatusAddBg.setColor(accent)
        myStatusAddBg.setStroke(dp(2f), panelColor)
        ImageViewCompat.setImageTintList(
            myStatusAddIcon,
            ColorStateList.valueOf(if (isLight) Color.WHITE else COLOR_WALLPAPER_DARK)
        )
        myStatusTitle.setTextColor(primaryText)
        myStatusSub.setTextColor(secondaryText)
        val focusStrokePx = dp(2f)
        val myStatusBg = FocusMemoryController.createFocusableBackground(
            context, Color.TRANSPARENT, 10f
        )
        myStatusRow.background = wrapWithStrokeInset(myStatusBg, focusStrokePx)
        myStatusRow.setOnFocusChangeListener { v, hasFocus ->
            myStatusBg.setColor(if (hasFocus) subSurface else Color.TRANSPARENT)
            myStatusBg.setStroke(
                if (hasFocus) focusStrokePx else 0,
                if (hasFocus) focusRing else Color.TRANSPARENT
            )
            FocusMemoryController.applyFocusAnimation(v, hasFocus)
        }

        rightPane.background = FocusMemoryController.createDoodleBackground(context, isLight)
        viewerCardBg.setColor(cardColor)
        viewerCardBg.setStroke(dp(1f), hairline)

        replyRow.setBackgroundColor(cardColor)
        replyPill.background = FocusMemoryController.createPillBackground(
            context, subSurface, hairline, 1f, focusRing
        )
        replyPill.setTextColor(secondaryText)

        sendBtnBg.setColor(accent)
        ImageViewCompat.setImageTintList(
            sendIcon,
            ColorStateList.valueOf(if (isLight) Color.WHITE else COLOR_WALLPAPER_DARK)
        )

        rebuildStatusList()
        rebuildChannelsList()
        renderViewer()
    }

    fun setUpdates(newStatuses: List<StatusEntry>, newChannels: List<ChannelEntry> = channels) {
        statuses = newStatuses
        channels = newChannels
        selectedStatus = if (statuses.isNotEmpty()) {
            statuses.firstOrNull { it.id == selectedStatus?.id } ?: statuses.first()
        } else {
            null
        }
        rebuildStatusList()
        rebuildChannelsList()
        renderViewer()
    }

    private fun rebuildStatusList() {
        val hadFocus = statusListContainer.hasFocus()
        val focusedIndex = if (hadFocus) {
            (0 until statusListContainer.childCount).firstOrNull { statusListContainer.getChildAt(it).hasFocus() } ?: -1
        } else {
            -1
        }
        val focusedId = if (focusedIndex >= 0) {
            statusListContainer.getChildAt(focusedIndex)?.tag as? String
        } else {
            null
        }
        statusListContainer.removeAllViews()
        statusRowBackgrounds.clear()
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val activeFill = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_ACTIVE_ROW_DARK
        val focusRing = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val unviewedRing = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val viewedRing = if (isLightTheme) COLOR_VIEWED_RING_LIGHT else COLOR_VIEWED_RING

        val focusStrokePx = dp(2f)
        if (statuses.isEmpty()) {
            val emptyView = TextView(context).apply {
                text = "No status updates yet"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(secondaryText)
                setPadding(dp(16f), dp(18f), dp(16f), dp(18f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            statusListContainer.addView(emptyView)
            return
        }
        statuses.forEach { entry ->
            val isSelected = entry.id == selectedStatus?.id
            val rowBg = FocusMemoryController.createFocusableBackground(
                context,
                if (isSelected) activeFill else Color.TRANSPARENT,
                10f
            )
            statusRowBackgrounds[entry.id] = rowBg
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
                setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2f) }
            }

            // Ringed avatar: #25D366 unviewed / #8696A0 viewed
            val ringFrame = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(2.5f), if (entry.isViewed) viewedRing else unviewedRing)
                }
                setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
                layoutParams = LayoutParams(dp(48f), dp(48f)).apply { marginEnd = dp(12f) }
            }
            val avatarText = TextView(context).apply {
                text = entry.initials
                textSize = 14f
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(entry.avatarColor)
                }
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            ringFrame.addView(avatarText)

            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameView = TextView(context).apply {
                text = entry.author
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val timeView = TextView(context).apply {
                text = entry.timestamp
                textSize = 12f
                fontFeatureSettings = "tnum"
                setTextColor(secondaryText)
            }
            textCol.addView(nameView)
            textCol.addView(timeView)

            row.addView(ringFrame)
            row.addView(textCol)

            row.setOnClickListener {
                selectedStatus = entry
                rebuildStatusList()
                renderViewer()
            }
            row.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    val prevId = selectedStatus?.id
                    if (prevId != null && prevId != entry.id) {
                        statusRowBackgrounds[prevId]?.setColor(Color.TRANSPARENT)
                    }
                    selectedStatus = entry
                    renderViewer()
                }
                rowBg.setColor(if (hasFocus || entry.id == selectedStatus?.id) activeFill else Color.TRANSPARENT)
                rowBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) focusRing else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
            statusListContainer.addView(row)
        }
        if (hadFocus && statusListContainer.childCount > 0) {
            val matchIdx = if (focusedId != null) {
                (0 until statusListContainer.childCount).firstOrNull { statusListContainer.getChildAt(it).tag == focusedId }
            } else {
                null
            }
            val targetIdx = (matchIdx ?: focusedIndex).coerceIn(0, statusListContainer.childCount - 1)
            val target = statusListContainer.getChildAt(targetIdx)
            target?.post { target.requestFocus() }
        }
    }

    private fun rebuildChannelsList() {
        val hadFocus = channelsContainer.hasFocus()
        val focusedIndex = if (hadFocus) {
            (0 until channelsContainer.childCount).firstOrNull { channelsContainer.getChildAt(it).hasFocus() } ?: -1
        } else {
            -1
        }
        val focusedId = if (focusedIndex >= 0) {
            channelsContainer.getChildAt(focusedIndex)?.tag as? String
        } else {
            null
        }
        channelsContainer.removeAllViews()
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val activeFill = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_ACTIVE_ROW_DARK
        val focusRing = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING

        val focusStrokePx = dp(2f)
        if (channels.isEmpty()) {
            val emptyView = TextView(context).apply {
                text = "No channels followed yet"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(secondaryText)
                setPadding(dp(16f), dp(18f), dp(16f), dp(18f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            channelsContainer.addView(emptyView)
            return
        }
        channels.forEach { ch ->
            val rowBg = FocusMemoryController.createFocusableBackground(context, Color.TRANSPARENT, 10f)
            val row = LinearLayout(context).apply {
                tag = ch.id
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                clipChildren = false
                clipToPadding = false
                background = wrapWithStrokeInset(rowBg, focusStrokePx)
                setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
                layoutParams = LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(2f) }
            }

            val iconBadge = ImageView(context).apply {
                setImageResource(R.drawable.ic_tv_channel)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
                layoutParams = LayoutParams(dp(44f), dp(44f)).apply { marginEnd = dp(12f) }
            }
            ImageViewCompat.setImageTintList(iconBadge, ColorStateList.valueOf(accent))

            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameView = TextView(context).apply {
                text = ch.name
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val snipView = TextView(context).apply {
                text = ch.snippet
                textSize = 12f
                setTextColor(secondaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(nameView)
            textCol.addView(snipView)

            row.addView(iconBadge)
            row.addView(textCol)

            if (ch.unreadCount > 0) {
                val badge = TextView(context).apply {
                    text = ch.unreadCount.toString()
                    textSize = 10.5f
                    fontFeatureSettings = "tnum"
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (isLightTheme) Color.WHITE else COLOR_WALLPAPER_DARK)
                    gravity = Gravity.CENTER
                    minWidth = dp(20f)
                    setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(10f).toFloat()
                        setColor(accent)
                    }
                    layoutParams = LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(8f) }
                }
                row.addView(badge)
            }

            row.setOnClickListener {
                onChannelClick(ch)
            }
            row.setOnFocusChangeListener { v, hasFocus ->
                rowBg.setColor(if (hasFocus) activeFill else Color.TRANSPARENT)
                rowBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) focusRing else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
            channelsContainer.addView(row)
        }
        if (hadFocus && channelsContainer.childCount > 0) {
            val matchIdx = if (focusedId != null) {
                (0 until channelsContainer.childCount).firstOrNull { channelsContainer.getChildAt(it).tag == focusedId }
            } else {
                null
            }
            val targetIdx = (matchIdx ?: focusedIndex).coerceIn(0, channelsContainer.childCount - 1)
            val target = channelsContainer.getChildAt(targetIdx)
            target?.post { target.requestFocus() }
        }
    }

    private fun renderViewer() {
        val status = selectedStatus
        if (status == null) {
            topOverlay.visibility = View.GONE
            replyRow.visibility = View.GONE
            val startColor = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_SUBSURFACE_DARK
            val endColor = if (isLightTheme) COLOR_PANEL_LIGHT else COLOR_WALLPAPER_DARK
            artworkGradientBg.colors = intArrayOf(startColor, endColor)
            artHeadline.text = "No status updates"
            artHeadline.textSize = 22f
            artHeadline.setTextColor(if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK)
            captionView.text = "Status updates from your contacts will appear here"
            captionView.setTextColor(if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK)
            return
        }

        topOverlay.visibility = View.VISIBLE
        replyRow.visibility = View.VISIBLE
        artHeadline.textSize = 30f
        artHeadline.setTextColor(Color.parseColor("#E9EDEF"))
        captionView.setTextColor(Color.parseColor("#D5E0E5"))
        artworkGradientBg.colors = intArrayOf(status.gradientStart, status.gradientEnd)
        authorAvatarCircle.setColor(status.avatarColor)
        authorAvatarText.text = status.initials
        authorNameView.text = status.author
        authorTimeView.text = status.timestamp
        artHeadline.text = status.headline
        captionView.text = status.caption

        segmentViews.forEachIndexed { idx, seg ->
            val bg = seg.background as? GradientDrawable
            val color = when {
                idx < status.activeSegment -> Color.parseColor("#E9EDEF")
                idx == status.activeSegment -> Color.parseColor("#25D366")
                else -> Color.argb(95, 255, 255, 255)
            }
            bg?.setColor(color)
        }
    }

    private fun showReplyDialog(status: StatusEntry) {
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val container = LinearLayout(context).apply {
            orientation = VERTICAL
            val pad = dp(20f)
            setPadding(pad, dp(12f), pad, dp(8f))
            setBackgroundColor(if (isLightTheme) COLOR_PANEL_LIGHT else COLOR_PANEL_DARK)
        }
        val input = EditText(context).apply {
            hint = "Write a reply…"
            setSingleLine(false)
            maxLines = 4
            textSize = 15f
            setTextColor(primaryText)
            setHintTextColor(secondaryText)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10f).toFloat()
                setColor(if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_SUBSURFACE_DARK)
                setStroke(dp(1f), if (isLightTheme) COLOR_HAIRLINE_LIGHT else COLOR_HAIRLINE_DARK)
            }
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        container.addView(input)

        AlertDialog.Builder(context)
            .setTitle("Reply to ${status.author}")
            .setView(container)
            .setPositiveButton("Send") { _, _ ->
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    onSendReply(status.author, text)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        private val COLOR_VIEWED_RING = Color.parseColor("#8696A0")
        private val COLOR_VIEWED_RING_LIGHT = Color.parseColor("#667781")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")
        private val COLOR_HAIRLINE_DARK = Color.parseColor("#222D34")

        private val COLOR_PANEL_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_SURFACE_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
        private val COLOR_HAIRLINE_LIGHT = Color.parseColor("#DCE2E6")
    }
}
