package dev.ferroustv.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import dev.ferroustv.app.R
import java.io.File
import java.util.concurrent.Executors

/**
 * Two-pane Updates (Status & Channels) view replacing the middle + right panes
 * when the Updates rail tab is active.
 * - Middle column (296dp): opaque elevated "Updates" header, scrollable
 *   "RECENT UPDATES" grouped by sender (My status first, then latest desc) with
 *   #25D366 unviewed / #8696A0 viewed rings, and "CHANNELS" section with real
 *   avatars, mute icons, and unread pills.
 * - Right pane (weight=1): doodle wallpaper + centered Status Viewer card (20dp radius)
 *   with dynamic segmented progress bars matching the sender's status count,
 *   real image/video thumbnail or downloaded media rendering, backgroundArgb fallback
 *   for text statuses, and explicit "Select to download photo/video" button when
 *   full media has not been downloaded yet (auto_download = false).
 */
class UpdatesPanelView(
    context: Context,
    private val onSendReply: (author: String, replyText: String) -> Unit = { _, _ -> },
    private val onChannelClick: (ChannelEntry) -> Unit = {},
    private val onDownloadStatusMedia: (StatusEntry) -> Unit = {}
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
        val activeSegment: Int = 1,
        val sender: String = "",
        val timestampMs: Long = 0L,
        val thumbnail: Bitmap? = null,
        val mediaPath: String? = null,
        val backgroundArgb: Int = 0,
        val kind: String = "text",
        val avatar: Bitmap? = null,
        val hasThumbnail: Boolean = false
    )

    data class ChannelEntry(
        val id: String,
        val name: String,
        val snippet: String,
        val unreadCount: Int,
        val avatar: Bitmap? = null,
        val isMuted: Boolean = false
    )

    private data class StatusGroup(
        val key: String,
        val author: String,
        val initials: String,
        val avatarColor: Int,
        val avatar: Bitmap?,
        val isMine: Boolean,
        val latestTimestampMs: Long,
        val items: List<StatusEntry> // chronological oldest-first
    )

    private var isLightTheme = false
    private var statuses: List<StatusEntry> = emptyList()
    private var statusGroups: List<StatusGroup> = emptyList()
    private var channels: List<ChannelEntry> = emptyList()
    private var selectedGroupKey: String? = null
    private var selectedItemIndex: Int = 0
    private val statusRowBackgrounds = mutableMapOf<String, GradientDrawable>()

    private val uiHandler = Handler(Looper.getMainLooper())
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private var decodedMediaPath: String? = null
    private var decodedMediaBitmap: Bitmap? = null

    // Middle pane views
    private val middlePane: LinearLayout
    private val middleHeader: LinearLayout
    private val headerTitle: TextView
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
    private val mediaImageView: ImageView
    private val topOverlay: LinearLayout
    private val segmentsRow: LinearLayout
    private val authorPillBg = GradientDrawable().apply { cornerRadius = dp(999f).toFloat() }
    private val authorAvatarCircle = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val authorAvatarText: TextView
    private val authorAvatarImage: ImageView
    private val authorNameView: TextView
    private val authorTimeView: TextView
    private val centerTextCol: LinearLayout
    private val artHeadline: TextView
    private val captionView: TextView
    private val downloadPill: LinearLayout
    private val downloadPillBg = GradientDrawable().apply { cornerRadius = dp(999f).toFloat() }
    private val downloadPillText: TextView
    private val mediaCaptionScrim: LinearLayout
    private val mediaCaptionText: TextView
    private val navControlsRow: LinearLayout
    private val prevBtn: TextView
    private val nextBtn: TextView
    private val counterView: TextView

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

        // Opaque elevated header prevents scrolled status/channel rows from overlapping "Updates"
        middleHeader = LinearLayout(context).apply {
            orientation = VERTICAL
            elevation = dp(6f).toFloat()
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        headerTitle = TextView(context).apply {
            text = "Updates"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(18f), dp(18f), dp(18f), dp(12f))
        }
        middleHeader.addView(headerTitle)
        middlePane.addView(middleHeader)

        // clipChildren = true & clipToPadding = true prevents drawing over header or off bottom
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val scrollBody = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(6f), 0, dp(10f))
        }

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
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
        }
        scrollBody.addView(statusListContainer)

        // CHANNELS section
        channelsLabel = TextView(context).apply {
            text = "CHANNELS"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            setPadding(dp(18f), dp(12f), dp(18f), dp(2f))
        }
        scrollBody.addView(channelsLabel)

        channelsContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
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

        // clipChildren = true prevents decorative circles from bleeding over bottom controls
        artworkGradientBg.cornerRadius = dp(20f).toFloat()
        artworkFrame = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            background = artworkGradientBg
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // Subtle decorative translucent vector circle accents (clipped inside artworkFrame)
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

        // Real media/thumbnail ImageView
        mediaImageView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        artworkFrame.addView(mediaImageView)

        // Top overlay: dynamic segmented progress bar + author pill
        topOverlay = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16f), dp(14f), dp(16f), dp(10f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        segmentsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(3f)
            ).apply { bottomMargin = dp(12f) }
        }
        topOverlay.addView(segmentsRow)

        val authorRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        authorPillBg.setColor(Color.argb(145, 11, 20, 26))
        val authorPill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = authorPillBg
            setPadding(dp(6f), dp(5f), dp(14f), dp(5f))
            layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val authorAvatarWrap = FrameLayout(context).apply {
            layoutParams = LayoutParams(dp(28f), dp(28f)).apply { marginEnd = dp(8f) }
        }
        authorAvatarText = TextView(context).apply {
            textSize = 11f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = authorAvatarCircle
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        authorAvatarImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            outlineProvider = ovalOutlineProvider
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        authorAvatarWrap.addView(authorAvatarText)
        authorAvatarWrap.addView(authorAvatarImage)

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
        authorPill.addView(authorAvatarWrap)
        authorPill.addView(authorTextCol)
        authorRow.addView(authorPill)
        topOverlay.addView(authorRow)
        artworkFrame.addView(topOverlay)

        // Centered headline + caption + optional download pill for text/undownloaded statuses
        centerTextCol = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28f), dp(48f), dp(28f), dp(24f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        artHeadline = TextView(context).apply {
            textSize = 28f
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
        val focusStrokePx = dp(2f)
        downloadPillBg.setColor(Color.argb(190, 0, 168, 132))
        downloadPillText = TextView(context).apply {
            text = "Select to download photo/video"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        downloadPill = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = wrapWithStrokeInset(downloadPillBg, focusStrokePx)
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14f) }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_download)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LayoutParams(dp(16f), dp(16f)).apply { marginEnd = dp(8f) }
                    ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(Color.WHITE))
                }
            )
            addView(downloadPillText)
            setOnClickListener {
                currentStatus()?.let(onDownloadStatusMedia)
            }
            setOnFocusChangeListener { v, hasFocus ->
                val ring = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
                downloadPillBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) ring else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        centerTextCol.addView(artHeadline)
        centerTextCol.addView(captionView)
        centerTextCol.addView(downloadPill)
        artworkFrame.addView(centerTextCol)

        // Bottom caption scrim for photo/video statuses
        mediaCaptionScrim = LinearLayout(context).apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(18f), dp(16f), dp(18f), dp(14f))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xCC0B141A.toInt(), Color.TRANSPARENT)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }
        mediaCaptionText = TextView(context).apply {
            textSize = 13.5f
            setTextColor(Color.parseColor("#E9EDEF"))
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        mediaCaptionScrim.addView(mediaCaptionText)
        artworkFrame.addView(mediaCaptionScrim)

        // Bottom Prev / counter / Next bar shown only when a sender has >1 status
        navControlsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        prevBtn = buildStepButton("Prev") { stepStatus(-1) }
        counterView = TextView(context).apply {
            textSize = 12f
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        nextBtn = buildStepButton("Next") { stepStatus(1) }
        navControlsRow.addView(prevBtn)
        navControlsRow.addView(counterView)
        navControlsRow.addView(nextBtn)

        viewerCard.addView(artworkFrame)
        viewerCard.addView(navControlsRow)
        rightPane.addView(viewerCard)

        addView(middlePane)
        addView(paneDivider)
        addView(rightPane)

        applyTheme(false)
    }

    private fun buildStepButton(label: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            layoutParams = LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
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
        middleHeader.setBackgroundColor(panelColor)
        paneDivider.setBackgroundColor(hairline)
        headerTitle.setTextColor(primaryText)
        recentLabel.setTextColor(secondaryText)
        channelsLabel.setTextColor(secondaryText)

        rightPane.background = FocusMemoryController.createDoodleBackground(context, isLight)
        viewerCardBg.setColor(cardColor)
        viewerCardBg.setStroke(dp(1f), hairline)

        downloadPillBg.setColor(accent)
        navControlsRow.setBackgroundColor(cardColor)
        counterView.setTextColor(secondaryText)
        val pillBgPrev = FocusMemoryController.createPillBackground(
            context, subSurface, hairline, 1f, focusRing
        )
        val pillBgNext = FocusMemoryController.createPillBackground(
            context, subSurface, hairline, 1f, focusRing
        )
        prevBtn.background = pillBgPrev
        prevBtn.setTextColor(primaryText)
        nextBtn.background = pillBgNext
        nextBtn.setTextColor(primaryText)

        rebuildStatusList()
        rebuildChannelsList()
        renderViewer()
    }

    fun setUpdates(newStatuses: List<StatusEntry>, newChannels: List<ChannelEntry> = channels) {
        val statusesChanged = newStatuses != statuses
        val channelsChanged = newChannels != channels
        if (!statusesChanged && !channelsChanged) return

        if (statusesChanged) {
            statuses = newStatuses
            statusGroups = groupStatuses(newStatuses)
            val existing = statusGroups.firstOrNull { it.key == selectedGroupKey }
            if (existing != null) {
                selectedItemIndex = selectedItemIndex.coerceIn(0, existing.items.lastIndex)
            } else {
                selectedGroupKey = statusGroups.firstOrNull()?.key
                selectedItemIndex = 0
            }
            rebuildStatusList()
            renderViewer()
        }
        if (channelsChanged) {
            channels = newChannels
            rebuildChannelsList()
        }
    }

    private fun groupStatuses(list: List<StatusEntry>): List<StatusGroup> {
        if (list.isEmpty()) return emptyList()
        val buckets = LinkedHashMap<String, MutableList<StatusEntry>>()
        for (entry in list) {
            val key = entry.sender.ifBlank { entry.author }
            buckets.getOrPut(key) { mutableListOf() }.add(entry)
        }
        val groups = buckets.entries.map { (key, entries) ->
            // Within each poster: chronological oldest-first
            val ordered = entries.sortedBy { it.timestampMs }
            val latest = ordered.maxOfOrNull { it.timestampMs } ?: 0L
            val first = ordered.last()
            val isMine = key.equals("me", ignoreCase = true) ||
                first.author.equals("My status", ignoreCase = true) ||
                first.author.equals("You", ignoreCase = true)
            StatusGroup(
                key = key,
                author = first.author,
                initials = first.initials,
                avatarColor = first.avatarColor,
                avatar = ordered.firstNotNullOfOrNull { it.avatar },
                isMine = isMine,
                latestTimestampMs = latest,
                items = ordered
            )
        }
        // "My status" first (if any), then contacts sorted by latest desc
        return groups.sortedWith(
            compareByDescending<StatusGroup> { it.isMine }
                .thenByDescending { it.latestTimestampMs }
        )
    }

    private fun currentGroup(): StatusGroup? =
        statusGroups.firstOrNull { it.key == selectedGroupKey } ?: statusGroups.firstOrNull()

    private fun currentStatus(): StatusEntry? {
        val group = currentGroup() ?: return null
        return group.items.getOrNull(selectedItemIndex.coerceIn(0, group.items.lastIndex))
    }

    private fun stepStatus(delta: Int) {
        val group = currentGroup() ?: return
        if (group.items.size <= 1) return
        selectedItemIndex = (selectedItemIndex + delta).coerceIn(0, group.items.lastIndex)
        renderViewer()
    }

    private fun rebuildStatusList() {
        val hadFocus = statusListContainer.hasFocus()
        val focusedIndex = if (hadFocus) {
            (0 until statusListContainer.childCount).firstOrNull { statusListContainer.getChildAt(it).hasFocus() } ?: -1
        } else {
            -1
        }
        val focusedKey = if (focusedIndex >= 0) {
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
        if (statusGroups.isEmpty()) {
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
        statusGroups.forEach { group ->
            val isSelected = group.key == selectedGroupKey
            val anyUnviewed = group.items.any { !it.isViewed }
            val latestEntry = group.items.last()
            val rowBg = FocusMemoryController.createFocusableBackground(
                context,
                if (isSelected) activeFill else Color.TRANSPARENT,
                10f
            )
            statusRowBackgrounds[group.key] = rowBg
            val row = LinearLayout(context).apply {
                tag = group.key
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
                    setStroke(dp(2.5f), if (anyUnviewed) unviewedRing else viewedRing)
                }
                setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
                layoutParams = LayoutParams(dp(48f), dp(48f)).apply { marginEnd = dp(12f) }
            }
            val bmp = group.avatar
            if (bmp != null && !bmp.isRecycled) {
                val img = ImageView(context).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = ovalOutlineProvider
                    clipToOutline = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                ringFrame.addView(img)
            } else {
                val avatarText = TextView(context).apply {
                    text = group.initials
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(group.avatarColor)
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                ringFrame.addView(avatarText)
            }

            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val nameView = TextView(context).apply {
                text = if (group.isMine) "My status" else group.author
                textSize = 14.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subText = if (group.items.size > 1) {
                "${latestEntry.timestamp}  •  ${group.items.size} updates"
            } else {
                latestEntry.timestamp
            }
            val timeView = TextView(context).apply {
                text = subText
                textSize = 12f
                fontFeatureSettings = "tnum"
                setTextColor(secondaryText)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(nameView)
            textCol.addView(timeView)

            row.addView(ringFrame)
            row.addView(textCol)

            row.setOnClickListener {
                if (selectedGroupKey == group.key && group.items.size > 1) {
                    selectedItemIndex = (selectedItemIndex + 1) % group.items.size
                } else {
                    selectedGroupKey = group.key
                    selectedItemIndex = 0
                }
                rebuildStatusList()
                renderViewer()
            }
            row.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    val prevKey = selectedGroupKey
                    if (prevKey != null && prevKey != group.key) {
                        statusRowBackgrounds[prevKey]?.setColor(Color.TRANSPARENT)
                        selectedItemIndex = 0
                    }
                    selectedGroupKey = group.key
                    renderViewer()
                }
                rowBg.setColor(if (hasFocus || group.key == selectedGroupKey) activeFill else Color.TRANSPARENT)
                rowBg.setStroke(
                    if (hasFocus) focusStrokePx else 0,
                    if (hasFocus) focusRing else Color.TRANSPARENT
                )
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
            statusListContainer.addView(row)
        }
        if (hadFocus && statusListContainer.childCount > 0) {
            val matchIdx = if (focusedKey != null) {
                (0 until statusListContainer.childCount).firstOrNull { statusListContainer.getChildAt(it).tag == focusedKey }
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

            val chBmp = ch.avatar
            if (chBmp != null && !chBmp.isRecycled) {
                val img = ImageView(context).apply {
                    setImageBitmap(chBmp)
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = ovalOutlineProvider
                    clipToOutline = true
                    layoutParams = LayoutParams(dp(44f), dp(44f)).apply { marginEnd = dp(12f) }
                }
                row.addView(img)
            } else {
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
                row.addView(iconBadge)
            }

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
            row.addView(textCol)

            if (ch.isMuted) {
                val muteIcon = ImageView(context).apply {
                    setImageResource(R.drawable.ic_mute)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LayoutParams(dp(15f), dp(15f)).apply { marginStart = dp(6f) }
                }
                ImageViewCompat.setImageTintList(muteIcon, ColorStateList.valueOf(secondaryText))
                row.addView(muteIcon)
            }

            if (ch.unreadCount > 0) {
                val badge = TextView(context).apply {
                    text = if (ch.unreadCount > 99) "99+" else ch.unreadCount.toString()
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
                    ).apply { marginStart = dp(6f) }
                }
                row.addView(badge)
            }

            row.setOnClickListener { onChannelClick(ch) }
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
        val group = currentGroup()
        val status = currentStatus()
        if (group == null || status == null) {
            topOverlay.visibility = View.GONE
            navControlsRow.visibility = View.GONE
            mediaImageView.visibility = View.GONE
            mediaCaptionScrim.visibility = View.GONE
            downloadPill.visibility = View.GONE
            centerTextCol.visibility = View.VISIBLE
            clearDecodedMediaBitmap()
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
        authorNameView.text = if (group.isMine) "My status" else status.author
        authorTimeView.text = status.timestamp

        val avatarBmp = status.avatar ?: group.avatar
        if (avatarBmp != null && !avatarBmp.isRecycled) {
            authorAvatarImage.setImageBitmap(avatarBmp)
            authorAvatarImage.visibility = View.VISIBLE
            authorAvatarText.visibility = View.GONE
        } else {
            authorAvatarImage.visibility = View.GONE
            authorAvatarText.visibility = View.VISIBLE
            authorAvatarCircle.setColor(status.avatarColor)
            authorAvatarText.text = status.initials
        }

        // Dynamic segmented progress bars matching real status count in this group
        val totalSegments = group.items.size.coerceIn(1, 20)
        val activeIdx = selectedItemIndex.coerceIn(0, totalSegments - 1)
        if (segmentsRow.childCount != totalSegments) {
            segmentsRow.removeAllViews()
            for (i in 0 until totalSegments) {
                val seg = View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(2f).toFloat()
                    }
                    layoutParams = LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (i > 0) marginStart = dp(4f)
                    }
                }
                segmentsRow.addView(seg)
            }
        }
        for (i in 0 until segmentsRow.childCount) {
            val seg = segmentsRow.getChildAt(i)
            val bg = seg.background as? GradientDrawable
            val color = when {
                i < activeIdx -> Color.parseColor("#E9EDEF")
                i == activeIdx -> Color.parseColor("#25D366")
                else -> Color.argb(95, 255, 255, 255)
            }
            bg?.setColor(color)
        }

        // Multi-status navigation bar
        if (group.items.size > 1) {
            navControlsRow.visibility = View.VISIBLE
            counterView.text = "${selectedItemIndex + 1} / ${group.items.size}"
            prevBtn.isEnabled = selectedItemIndex > 0
            prevBtn.alpha = if (selectedItemIndex > 0) 1f else 0.4f
            nextBtn.isEnabled = selectedItemIndex < group.items.lastIndex
            nextBtn.alpha = if (selectedItemIndex < group.items.lastIndex) 1f else 0.4f
        } else {
            navControlsRow.visibility = View.GONE
        }

        // Background: real backgroundArgb for text statuses, else gradientStart/gradientEnd
        if (status.backgroundArgb != 0) {
            artworkGradientBg.colors = intArrayOf(status.backgroundArgb, status.backgroundArgb)
        } else {
            artworkGradientBg.colors = intArrayOf(status.gradientStart, status.gradientEnd)
        }

        val kindLower = status.kind.lowercase()
        val isMediaStatus = kindLower == "image" || kindLower == "photo" || kindLower == "video"
        val hasDownloadedMedia = !status.mediaPath.isNullOrBlank() && File(status.mediaPath).exists()
        val thumbBmp = status.thumbnail?.takeIf { !it.isRecycled }

        if (hasDownloadedMedia) {
            val path = status.mediaPath!!
            centerTextCol.visibility = View.GONE
            downloadPill.visibility = View.GONE
            mediaImageView.scaleType = ImageView.ScaleType.FIT_CENTER
            mediaImageView.visibility = View.VISIBLE
            if (decodedMediaPath == path && decodedMediaBitmap != null && !decodedMediaBitmap!!.isRecycled) {
                mediaImageView.setImageBitmap(decodedMediaBitmap)
            } else {
                mediaImageView.setImageBitmap(thumbBmp)
                loadStatusMediaAsync(path)
            }
            if (status.caption.isNotBlank()) {
                mediaCaptionScrim.visibility = View.VISIBLE
                mediaCaptionText.text = status.caption
            } else {
                mediaCaptionScrim.visibility = View.GONE
            }
        } else if (thumbBmp != null) {
            clearDecodedMediaBitmap()
            mediaImageView.scaleType = ImageView.ScaleType.CENTER_CROP
            mediaImageView.setImageBitmap(thumbBmp)
            mediaImageView.visibility = View.VISIBLE
            mediaCaptionScrim.visibility = View.GONE
            if (isMediaStatus) {
                centerTextCol.visibility = View.VISIBLE
                artHeadline.text = if (kindLower == "video") "Video status" else "Photo status"
                artHeadline.textSize = 20f
                artHeadline.setTextColor(Color.parseColor("#E9EDEF"))
                captionView.text = status.caption
                captionView.setTextColor(Color.parseColor("#E9EDEF"))
                downloadPillText.text = if (kindLower == "video") "Select to download video" else "Select to download photo"
                downloadPill.visibility = View.VISIBLE
            } else {
                centerTextCol.visibility = View.GONE
                downloadPill.visibility = View.GONE
            }
        } else {
            clearDecodedMediaBitmap()
            mediaImageView.setImageDrawable(null)
            mediaImageView.visibility = View.GONE
            mediaCaptionScrim.visibility = View.GONE
            centerTextCol.visibility = View.VISIBLE
            artHeadline.textSize = if (isMediaStatus) 22f else 28f
            artHeadline.setTextColor(Color.parseColor("#E9EDEF"))
            captionView.setTextColor(Color.parseColor("#D5E0E5"))
            if (isMediaStatus) {
                artHeadline.text = if (kindLower == "video") "Video status" else "Photo status"
                captionView.text = status.caption.ifBlank { "Full media not downloaded yet" }
                downloadPillText.text = if (kindLower == "video") "Select to download video" else "Select to download photo"
                downloadPill.visibility = View.VISIBLE
            } else {
                artHeadline.text = status.headline
                captionView.text = status.caption
                downloadPill.visibility = View.GONE
            }
        }
    }

    private fun loadStatusMediaAsync(path: String) {
        decodedMediaPath = path
        if (decodeExecutor.isShutdown) return
        decodeExecutor.execute {
            val bmp = try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    null
                } else {
                    var sample = 1
                    while (bounds.outWidth / sample > 960 || bounds.outHeight / sample > 960) {
                        sample *= 2
                    }
                    BitmapFactory.decodeFile(
                        path,
                        BitmapFactory.Options().apply {
                            inSampleSize = sample
                            inPreferredConfig = Bitmap.Config.RGB_565
                        }
                    )
                }
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            uiHandler.post {
                if (decodedMediaPath != path) {
                    bmp?.recycle()
                    return@post
                }
                val old = decodedMediaBitmap
                decodedMediaBitmap = bmp
                if (bmp != null && !bmp.isRecycled) {
                    mediaImageView.scaleType = ImageView.ScaleType.FIT_CENTER
                    mediaImageView.setImageBitmap(bmp)
                    mediaImageView.visibility = View.VISIBLE
                }
                if (old != null && old !== bmp && !old.isRecycled) {
                    old.recycle()
                }
            }
        }
    }

    private fun clearDecodedMediaBitmap() {
        decodedMediaPath = null
        val old = decodedMediaBitmap
        decodedMediaBitmap = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }

    override fun onDetachedFromWindow() {
        uiHandler.removeCallbacksAndMessages(null)
        decodeExecutor.shutdownNow()
        clearDecodedMediaBitmap()
        super.onDetachedFromWindow()
    }

    private fun wrapWithStrokeInset(drawable: GradientDrawable, strokePx: Int): LayerDrawable {
        val inset = (strokePx / 2).coerceAtLeast(1)
        return LayerDrawable(arrayOf<Drawable>(drawable)).apply {
            setLayerInset(0, inset, inset, inset, inset)
        }
    }

    private fun dp(value: Float): Int = FocusMemoryController.dpToPxInt(context, value)

    companion object {
        private val ovalOutlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }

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
