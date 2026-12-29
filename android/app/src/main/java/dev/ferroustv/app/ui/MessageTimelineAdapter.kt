package dev.ferroustv.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import dev.ferroustv.app.R

/**
 * Fixed-size, stable-ID RecyclerView adapter for Pane 3 (Message Timeline).
 * Stitch × zapfast styling:
 * - Asymmetric 12dp bubble tails + 1dp raised top edge via FocusMemoryController.createBubbleBackground
 * - Centered TODAY / YESTERDAY date separator pill on first message or date change
 * - Quoted reply block with 3dp emerald left accent bar and #182229 / #F0F2F5 fill (WRAP_CONTENT!)
 * - 18-bar visual voice-note waveform with circular vector ic_play, scrubber dot, and 1.5× speed pill
 * - Crisp vector media/sticker/document cards (zero muddy overlays in Light mode)
 * - Floating corner reaction pill when reactions.isNotEmpty()
 * - Right-aligned footer with tabular timestamp and vector delivery ticks (no UI emojis)
 */
class MessageTimelineAdapter(
    private val focusMemory: FocusMemoryController,
    private val onMessageClicked: (MessageItem) -> Unit,
    private val onMessageLongPressed: (MessageItem, View) -> Unit
) : ListAdapter<MessageTimelineAdapter.MessageItem, MessageTimelineAdapter.MessageViewHolder>(DiffCallback) {

    enum class DeliveryStatus { SENDING, SENT, DELIVERED, READ, FAILED }

    enum class MediaKind { NONE, IMAGE, VIDEO, VOICE_NOTE, STICKER, DOCUMENT }

    data class MessageItem(
        val stableId: Long,
        val msgId: String,
        val senderName: String?,
        val text: String,
        val spans: List<SpanFormatter.MarkupSpan> = emptyList(),
        val timestampLabel: String,
        val isOutgoing: Boolean,
        val deliveryStatus: DeliveryStatus = DeliveryStatus.READ,
        val quotedSender: String? = null,
        val quotedText: String? = null,
        val mediaKind: MediaKind = MediaKind.NONE,
        val mediaLabel: String? = null,
        val mediaDurationLabel: String? = null,
        val mediaPath: String? = null,
        val reactions: List<String> = emptyList(),
        val isStarred: Boolean = false,
        val dateHeader: String? = null,
        val speedLabel: String? = null,
        val playedBarCount: Int = VOICE_PLAYED_COUNT,
        val thumbnailBitmap: Bitmap? = null,
        val showSenderName: Boolean = true,
        val waveformBars: List<Int>? = null
    )

    var isLightTheme: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    var deferMediaPreviews: Boolean = false

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).stableId

    override fun getItemViewType(position: Int): Int =
        if (getItem(position).isOutgoing) VIEW_TYPE_OUT else VIEW_TYPE_IN

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val ctx = parent.context
        val isOut = viewType == VIEW_TYPE_OUT

        val itemRoot = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(ctx, 2f)
                bottomMargin = dp(ctx, 4f)
            }
        }

        // Centered date separator pill (TODAY / YESTERDAY)
        val datePillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 8f).toFloat()
        }
        val datePill = TextView(ctx).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = datePillBg
            setPadding(dp(ctx, 12f), dp(ctx, 4f), dp(ctx, 12f), dp(ctx, 4f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(ctx, 6f)
                bottomMargin = dp(ctx, 8f)
            }
        }
        itemRoot.addView(datePill)

        val rowContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (isOut) Gravity.END else Gravity.START
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(ctx, if (isOut) 72f else 8f)
                marginEnd = dp(ctx, if (isOut) 8f else 72f)
            }
        }

        // Vertical wrapper so the reaction pill sits BELOW the bubble in normal flow (never overlapped)
        val bubbleWrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isOut) Gravity.END else Gravity.START
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val bubble = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            isLongClickable = true
            setPadding(dp(ctx, 12f), dp(ctx, 8f), dp(ctx, 12f), dp(ctx, 6f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val senderView = TextView(ctx).apply {
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 2f)
            }
        }

        // Quoted reply block (MUST stay WRAP_CONTENT so bubbles never clip on MiTV4I!)
        val quoteContainerBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 6f).toFloat()
        }
        val quoteContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            background = quoteContainerBg
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 6f)
            }
        }
        val quoteBar = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                dp(ctx, 3f),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val quoteTextCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 8f), dp(ctx, 5f), dp(ctx, 10f), dp(ctx, 5f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val quoteSenderView = TextView(ctx).apply {
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            maxWidth = dp(ctx, 330f)
        }
        val quoteBodyView = TextView(ctx).apply {
            textSize = 12f
            maxLines = 2
            maxWidth = dp(ctx, 330f)
        }
        quoteTextCol.addView(quoteSenderView)
        quoteTextCol.addView(quoteBodyView)
        quoteContainer.addView(quoteBar)
        quoteContainer.addView(quoteTextCol)

        // Media / sticker / document card (clean fill + optional inline thumbnail + download pill)
        val mediaCardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 8f).toFloat()
        }
        val mediaCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 6f), dp(ctx, 6f), dp(ctx, 6f), dp(ctx, 6f))
            background = mediaCardBg
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 6f)
            }
        }
        val mediaThumbRadius = dp(ctx, 6f).toFloat()
        val mediaThumbView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, mediaThumbRadius)
                }
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                dp(ctx, 220f),
                dp(ctx, 148f)
            ).apply {
                bottomMargin = dp(ctx, 6f)
            }
        }
        val mediaMetaRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 4f), dp(ctx, 2f), dp(ctx, 6f), dp(ctx, 2f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val mediaIconBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }
        val mediaIconView = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = mediaIconBg
            setPadding(dp(ctx, 7f), dp(ctx, 7f), dp(ctx, 7f), dp(ctx, 7f))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 34f), dp(ctx, 34f)).apply {
                marginEnd = dp(ctx, 10f)
            }
        }
        val mediaTextCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val mediaLabelView = TextView(ctx).apply {
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            maxWidth = dp(ctx, 240f)
        }
        val mediaDownloadPillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 10f).toFloat()
        }
        val mediaDownloadPill = TextView(ctx).apply {
            text = "Download"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            visibility = View.GONE
            background = mediaDownloadPillBg
            setPadding(dp(ctx, 8f), dp(ctx, 2f), dp(ctx, 8f), dp(ctx, 2f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(ctx, 4f)
            }
        }
        mediaTextCol.addView(mediaLabelView)
        mediaTextCol.addView(mediaDownloadPill)
        mediaMetaRow.addView(mediaIconView)
        mediaMetaRow.addView(mediaTextCol)
        mediaCard.addView(mediaThumbView)
        mediaCard.addView(mediaMetaRow)

        // Visual voice-note waveform container (18 crisp vertical bars + play + scrubber + 1.5×)
        val voiceCardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 8f).toFloat()
        }
        val voiceCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(ctx, 8f), dp(ctx, 6f), dp(ctx, 8f), dp(ctx, 6f))
            background = voiceCardBg
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(ctx, 6f)
            }
        }
        val voicePlayBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }
        val voicePlayIcon = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_play)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = voicePlayBg
            setPadding(dp(ctx, 8f), dp(ctx, 8f), dp(ctx, 8f), dp(ctx, 8f))
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 34f), dp(ctx, 34f)).apply {
                marginEnd = dp(ctx, 8f)
            }
        }
        val voiceScrubberDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_BLUE_DARK)
        }
        val voiceScrubberDot = View(ctx).apply {
            background = voiceScrubberDotBg
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 8f), dp(ctx, 8f)).apply {
                marginStart = dp(ctx, 1f)
                marginEnd = dp(ctx, 2f)
            }
        }
        val waveformBars = mutableListOf<View>()
        val waveformRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(ctx, 28f)
            )
        }
        for (i in WAVEFORM_HEIGHTS_DP.indices) {
            val bar = View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 2f).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 3f),
                    dp(ctx, WAVEFORM_HEIGHTS_DP[i])
                ).apply {
                    marginEnd = dp(ctx, 2.5f)
                }
            }
            waveformBars.add(bar)
            waveformRow.addView(bar)
        }
        waveformRow.addView(voiceScrubberDot, VOICE_PLAYED_COUNT.coerceIn(0, waveformBars.size))
        val voiceMetaCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(ctx, 6f)
            }
        }
        val voiceSpeedBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 10f).toFloat()
        }
        val voiceSpeedPill = TextView(ctx).apply {
            text = "1×"
            textSize = 10f
            maxLines = 1
            isSingleLine = true
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            background = voiceSpeedBg
            setPadding(dp(ctx, 7f), dp(ctx, 2f), dp(ctx, 7f), dp(ctx, 2f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val voiceDurationView = TextView(ctx).apply {
            textSize = 10f
            maxLines = 1
            isSingleLine = true
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(ctx, 2f)
            }
        }
        voiceMetaCol.addView(voiceSpeedPill)
        voiceMetaCol.addView(voiceDurationView)
        voiceCard.addView(voicePlayIcon)
        voiceCard.addView(waveformRow)
        voiceCard.addView(voiceMetaCol)

        // Body text formatted with SpanFormatter (maxWidth = 360dp to prevent MiTV4I clipping)
        val bodyView = TextView(ctx).apply {
            textSize = 15f
            maxWidth = dp(ctx, 360f)
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Right-aligned footer row: star vector + tabular timestamp + vector delivery tick
        val footerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.END
                topMargin = dp(ctx, 3f)
            }
        }
        val starIcon = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_nav_star)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 11f), dp(ctx, 11f)).apply {
                marginEnd = dp(ctx, 3f)
            }
        }
        val timeView = TextView(ctx).apply {
            textSize = 11f
            fontFeatureSettings = "tnum"
        }
        val tickIcon = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 15f), dp(ctx, 15f)).apply {
                marginStart = dp(ctx, 4f)
            }
        }
        footerRow.addView(starIcon)
        footerRow.addView(timeView)
        footerRow.addView(tickIcon)

        bubble.addView(senderView)
        bubble.addView(quoteContainer)
        bubble.addView(mediaCard)
        bubble.addView(voiceCard)
        bubble.addView(bodyView)
        bubble.addView(footerRow)
        bubbleWrap.addView(bubble)

        // Reaction pill placed below the bubble in vertical layout flow — cannot be overlapped when focused
        val reactionPillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 14f).toFloat()
        }
        val reactionPill = TextView(ctx).apply {
            gravity = Gravity.CENTER
            minHeight = dp(ctx, 28f)
            textSize = 13f
            maxLines = 1
            isSingleLine = true
            includeFontPadding = true
            visibility = View.GONE
            background = reactionPillBg
            elevation = dp(ctx, 3f).toFloat()
            translationZ = dp(ctx, 6f).toFloat()
            setPadding(dp(ctx, 12f), dp(ctx, 5f), dp(ctx, 12f), dp(ctx, 5f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = if (isOut) Gravity.START else Gravity.END
                topMargin = dp(ctx, 6f)
                marginStart = dp(ctx, 10f)
                marginEnd = dp(ctx, 10f)
            }
        }
        bubbleWrap.addView(reactionPill)
        rowContainer.addView(bubbleWrap)
        itemRoot.addView(rowContainer)

        val holder = MessageViewHolder(
            itemRoot = itemRoot,
            datePill = datePill,
            datePillBg = datePillBg,
            rowContainer = rowContainer,
            bubbleWrap = bubbleWrap,
            bubble = bubble,
            senderView = senderView,
            quoteContainer = quoteContainer,
            quoteContainerBg = quoteContainerBg,
            quoteBar = quoteBar,
            quoteSenderView = quoteSenderView,
            quoteBodyView = quoteBodyView,
            mediaCard = mediaCard,
            mediaCardBg = mediaCardBg,
            mediaThumbView = mediaThumbView,
            mediaIconView = mediaIconView,
            mediaIconBg = mediaIconBg,
            mediaLabelView = mediaLabelView,
            mediaDownloadPill = mediaDownloadPill,
            mediaDownloadPillBg = mediaDownloadPillBg,
            voiceCard = voiceCard,
            voiceCardBg = voiceCardBg,
            voicePlayIcon = voicePlayIcon,
            voicePlayBg = voicePlayBg,
            waveformRow = waveformRow,
            voiceScrubberDot = voiceScrubberDot,
            voiceScrubberDotBg = voiceScrubberDotBg,
            waveformBars = waveformBars,
            voiceSpeedPill = voiceSpeedPill,
            voiceSpeedBg = voiceSpeedBg,
            voiceDurationView = voiceDurationView,
            bodyView = bodyView,
            reactionPill = reactionPill,
            reactionPillBg = reactionPillBg,
            starIcon = starIcon,
            timeView = timeView,
            tickIcon = tickIcon
        )

        // Attach listeners once per ViewHolder to avoid per-bind allocations
        bubble.setOnFocusChangeListener { v, hasFocus ->
            val accentColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
            FocusMemoryController.applyFocusAnimation(v, hasFocus, null, accentColor)
            if (hasFocus) {
                holder.boundItem?.let {
                    focusMemory.rememberFocus(FocusMemoryController.PaneId.MESSAGE_TIMELINE, it.stableId)
                }
            }
        }
        bubble.setOnClickListener {
            holder.boundItem?.let(onMessageClicked)
        }
        bubble.setOnLongClickListener { v ->
            holder.boundItem?.let { onMessageLongPressed(it, v) }
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        val item = getItem(position)
        holder.boundItem = item
        val ctx = holder.bubble.context

        val bubbleColor = when {
            item.isOutgoing && isLightTheme -> COLOR_OUT_LIGHT
            item.isOutgoing -> COLOR_OUT_DARK
            isLightTheme -> COLOR_IN_LIGHT
            else -> COLOR_IN_DARK
        }
        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accentColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val readBlue = if (isLightTheme) COLOR_BLUE_LIGHT else COLOR_BLUE_DARK
        val subSurface = if (isLightTheme) COLOR_QUOTE_LIGHT else COLOR_QUOTE_DARK
        val hairlineColor = if (isLightTheme) COLOR_HAIRLINE_LIGHT else COLOR_HAIRLINE_DARK
        val unplayedBarColor = if (isLightTheme) COLOR_UNPLAYED_BAR_LIGHT else COLOR_UNPLAYED_BAR_DARK
        val dangerColor = if (isLightTheme) COLOR_DANGER_LIGHT else COLOR_DANGER

        // Date separator pill (only when real dateHeader is provided)
        val resolvedDate = resolveDateHeader(position, item)
        if (resolvedDate != null) {
            holder.datePill.visibility = View.VISIBLE
            holder.datePill.text = resolvedDate
            holder.datePill.setTextColor(secondaryText)
            holder.datePillBg.setColor(if (isLightTheme) COLOR_IN_LIGHT else COLOR_DATE_PILL_DARK)
            holder.datePillBg.setStroke(dp(ctx, 1f), hairlineColor)
        } else {
            holder.datePill.visibility = View.GONE
        }

        // First-in-run determines whether to render the asymmetric 3dp bubble tail corner
        val prev = if (position > 0) getItem(position - 1) else null
        val isFirstInRun = prev == null ||
            prev.isOutgoing != item.isOutgoing ||
            resolvedDate != null ||
            (prev.senderName != item.senderName)

        // Avoid recreating bubble drawable when (isOutgoing, isFirstInRun, isLightTheme) is unchanged
        val bubbleKey = (if (item.isOutgoing) 1 else 0) or
            (if (isFirstInRun) 2 else 0) or
            (if (isLightTheme) 4 else 0)
        if (holder.lastBubbleKey != bubbleKey) {
            holder.lastBubbleKey = bubbleKey
            holder.bubble.background = FocusMemoryController.createBubbleBackground(
                ctx = ctx,
                fillColor = bubbleColor,
                isOutgoing = item.isOutgoing,
                isFirstInRun = isFirstInRun,
                isLight = isLightTheme
            )
        }

        // Group sender name ONLY when showSenderName == true (never 1-on-1 DMs)
        if (!item.isOutgoing && item.showSenderName && !item.senderName.isNullOrBlank()) {
            holder.senderView.visibility = View.VISIBLE
            holder.senderView.text = item.senderName
            holder.senderView.setTextColor(accentColor)
        } else {
            holder.senderView.visibility = View.GONE
        }

        // Quoted reply block with 3dp emerald vertical accent bar
        if (!item.quotedText.isNullOrBlank()) {
            holder.quoteContainer.visibility = View.VISIBLE
            holder.quoteContainerBg.setColor(subSurface)
            holder.quoteBar.setBackgroundColor(accentColor)
            holder.quoteSenderView.text = item.quotedSender ?: "Quoted"
            holder.quoteSenderView.setTextColor(accentColor)
            holder.quoteBodyView.text = item.quotedText
            holder.quoteBodyView.setTextColor(secondaryText)
        } else {
            holder.quoteContainer.visibility = View.GONE
        }

        // Voice-note visual waveform vs Media/Sticker/Doc vector card
        when (item.mediaKind) {
            MediaKind.VOICE_NOTE -> {
                holder.mediaCard.visibility = View.GONE
                holder.voiceCard.visibility = View.VISIBLE
                holder.voiceCardBg.setColor(subSurface)
                holder.voiceCardBg.setStroke(dp(ctx, 1f), hairlineColor)

                holder.voicePlayBg.setColor(accentColor)
                ImageViewCompat.setImageTintList(
                    holder.voicePlayIcon,
                    ColorStateList.valueOf(if (isLightTheme) Color.WHITE else COLOR_WALLPAPER_DARK)
                )
                holder.voiceScrubberDotBg.setColor(readBlue)
                val playedCount = item.playedBarCount.coerceIn(0, holder.waveformBars.size)
                val currentDotIdx = holder.waveformRow.indexOfChild(holder.voiceScrubberDot)
                if (currentDotIdx != playedCount) {
                    if (currentDotIdx >= 0) holder.waveformRow.removeView(holder.voiceScrubberDot)
                    holder.waveformRow.addView(holder.voiceScrubberDot, playedCount)
                }
                val realBars = item.waveformBars
                val maxBarVal = realBars?.maxOrNull()?.coerceAtLeast(1) ?: 100
                holder.waveformBars.forEachIndexed { idx, bar ->
                    val heightDp = if (!realBars.isNullOrEmpty()) {
                        val sampleIdx = (idx * realBars.size) / holder.waveformBars.size
                        val raw = realBars[sampleIdx.coerceIn(0, realBars.lastIndex)].coerceAtLeast(0)
                        4f + (raw.toFloat() / maxBarVal.toFloat()) * 18f
                    } else {
                        WAVEFORM_HEIGHTS_DP[idx]
                    }
                    val targetPx = dp(ctx, heightDp)
                    val lp = bar.layoutParams
                    if (lp != null && lp.height != targetPx) {
                        lp.height = targetPx
                        bar.layoutParams = lp
                    }
                    val bg = bar.background as? GradientDrawable
                    bg?.setColor(if (idx < playedCount) accentColor else unplayedBarColor)
                }
                holder.voiceSpeedBg.setColor(
                    Color.argb(46, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
                )
                holder.voiceSpeedPill.text = item.speedLabel ?: "1×"
                holder.voiceSpeedPill.setTextColor(accentColor)
                val durationLabel = item.mediaDurationLabel.orEmpty()
                holder.voiceDurationView.text = durationLabel
                holder.voiceDurationView.visibility = if (durationLabel.isNotBlank()) View.VISIBLE else View.GONE
                holder.voiceDurationView.setTextColor(secondaryText)
            }

            MediaKind.IMAGE, MediaKind.VIDEO, MediaKind.STICKER, MediaKind.DOCUMENT -> {
                holder.voiceCard.visibility = View.GONE
                holder.mediaCard.visibility = View.VISIBLE
                holder.mediaCardBg.setColor(subSurface)
                holder.mediaCardBg.setStroke(dp(ctx, 1f), hairlineColor)

                val thumbBmp = item.thumbnailBitmap
                val showThumb = thumbBmp != null && !thumbBmp.isRecycled &&
                    (item.mediaKind == MediaKind.IMAGE ||
                        item.mediaKind == MediaKind.VIDEO ||
                        item.mediaKind == MediaKind.STICKER)
                if (showThumb) {
                    holder.mediaThumbView.scaleType = if (item.mediaKind == MediaKind.STICKER) {
                        ImageView.ScaleType.FIT_CENTER
                    } else {
                        ImageView.ScaleType.CENTER_CROP
                    }
                    holder.mediaThumbView.setImageBitmap(thumbBmp)
                    holder.mediaThumbView.visibility = View.VISIBLE
                } else {
                    holder.mediaThumbView.setImageDrawable(null)
                    holder.mediaThumbView.visibility = View.GONE
                }

                val iconRes = when (item.mediaKind) {
                    MediaKind.IMAGE -> R.drawable.ic_image
                    MediaKind.VIDEO -> R.drawable.ic_play
                    MediaKind.STICKER -> R.drawable.ic_sticker
                    MediaKind.DOCUMENT -> R.drawable.ic_doc
                    else -> R.drawable.ic_doc
                }
                holder.mediaIconView.setImageResource(iconRes)
                holder.mediaIconBg.setColor(
                    Color.argb(42, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
                )
                ImageViewCompat.setImageTintList(holder.mediaIconView, ColorStateList.valueOf(accentColor))

                val needsDownload = item.mediaPath.isNullOrBlank() &&
                    (item.mediaKind == MediaKind.IMAGE ||
                        item.mediaKind == MediaKind.VIDEO ||
                        item.mediaKind == MediaKind.DOCUMENT ||
                        item.mediaKind == MediaKind.STICKER)
                val label = buildString {
                    append(item.mediaLabel ?: item.mediaKind.name.lowercase().replaceFirstChar { it.uppercase() })
                    if (!item.mediaDurationLabel.isNullOrBlank()) {
                        append("  •  ")
                        append(item.mediaDurationLabel)
                    }
                    if (!needsDownload && deferMediaPreviews && item.mediaKind == MediaKind.IMAGE) {
                        append(" (loading)")
                    }
                }
                holder.mediaLabelView.text = label
                holder.mediaLabelView.setTextColor(primaryText)

                if (needsDownload) {
                    holder.mediaDownloadPill.visibility = View.VISIBLE
                    holder.mediaDownloadPill.text = if (item.mediaKind == MediaKind.VIDEO) "Tap to download video" else "Tap to download"
                    holder.mediaDownloadPill.setTextColor(accentColor)
                    holder.mediaDownloadPillBg.setColor(
                        Color.argb(38, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
                    )
                } else {
                    holder.mediaDownloadPill.visibility = View.GONE
                }
            }

            MediaKind.NONE -> {
                holder.mediaCard.visibility = View.GONE
                holder.voiceCard.visibility = View.GONE
                holder.mediaThumbView.setImageDrawable(null)
                holder.mediaThumbView.visibility = View.GONE
            }
        }

        // Message body with SpanFormatter
        if (item.text.isNotEmpty()) {
            holder.bodyView.visibility = View.VISIBLE
            val codeBgColor = if (isLightTheme) COLOR_CODE_BG_LIGHT else COLOR_CODE_BG_DARK
            val linkColor = if (isLightTheme) COLOR_BLUE_LIGHT else COLOR_LINK_DARK
            holder.bodyView.text = SpanFormatter.format(
                context = ctx,
                text = item.text,
                spans = item.spans,
                accentColor = accentColor,
                quoteColor = accentColor,
                codeBackgroundColor = codeBgColor,
                linkColor = linkColor
            )
            holder.bodyView.setTextColor(primaryText)
        } else {
            holder.bodyView.visibility = View.GONE
        }

        // Reaction pill grouped by emoji with real counts (e.g. "👍 3  ❤️ 2")
        val bubbleLp = holder.bubble.layoutParams as LinearLayout.LayoutParams
        val rowLp = holder.rowContainer.layoutParams as LinearLayout.LayoutParams
        bubbleLp.bottomMargin = 0
        if (item.reactions.isNotEmpty()) {
            val grouped = LinkedHashMap<String, Int>()
            for (emoji in item.reactions) {
                if (emoji.isNotBlank()) {
                    grouped[emoji] = (grouped[emoji] ?: 0) + 1
                }
            }
            if (grouped.isNotEmpty()) {
                holder.reactionPill.visibility = View.VISIBLE
                holder.reactionPill.text = grouped.entries.joinToString("  ") { (emoji, count) ->
                    if (count > 1) "$emoji $count" else emoji
                }
                holder.reactionPill.setTextColor(primaryText)
                holder.reactionPillBg.setColor(if (isLightTheme) COLOR_IN_LIGHT else COLOR_IN_DARK)
                holder.reactionPillBg.setStroke(dp(ctx, 1f), hairlineColor)
                rowLp.bottomMargin = dp(ctx, 6f)
            } else {
                holder.reactionPill.visibility = View.GONE
                rowLp.bottomMargin = dp(ctx, 2f)
            }
        } else {
            holder.reactionPill.visibility = View.GONE
            rowLp.bottomMargin = dp(ctx, 2f)
        }
        holder.bubble.layoutParams = bubbleLp
        holder.rowContainer.layoutParams = rowLp

        // Footer: vector star + tabular timestamp + vector delivery ticks
        holder.starIcon.visibility = if (item.isStarred) View.VISIBLE else View.GONE
        ImageViewCompat.setImageTintList(holder.starIcon, ColorStateList.valueOf(secondaryText))

        holder.timeView.text = item.timestampLabel
        holder.timeView.setTextColor(
            if (item.isOutgoing && item.deliveryStatus == DeliveryStatus.FAILED) dangerColor else secondaryText
        )

        if (item.isOutgoing && item.deliveryStatus != DeliveryStatus.FAILED) {
            holder.tickIcon.visibility = View.VISIBLE
            val tickRes = when (item.deliveryStatus) {
                DeliveryStatus.SENDING -> R.drawable.ic_clock
                DeliveryStatus.SENT -> R.drawable.ic_tick_single
                DeliveryStatus.DELIVERED, DeliveryStatus.READ -> R.drawable.ic_tick_double
                DeliveryStatus.FAILED -> R.drawable.ic_clock
            }
            holder.tickIcon.setImageResource(tickRes)
            val tickColor = if (item.deliveryStatus == DeliveryStatus.READ) readBlue else secondaryText
            ImageViewCompat.setImageTintList(holder.tickIcon, ColorStateList.valueOf(tickColor))
        } else {
            holder.tickIcon.visibility = View.GONE
        }
    }

    private fun resolveDateHeader(position: Int, item: MessageItem): String? {
        if (!item.dateHeader.isNullOrBlank()) {
            val prevHeader = if (position > 0) getItem(position - 1).dateHeader else null
            return if (position == 0 || prevHeader != item.dateHeader) item.dateHeader else null
        }
        return null
    }

    class MessageViewHolder(
        val itemRoot: LinearLayout,
        val datePill: TextView,
        val datePillBg: GradientDrawable,
        val rowContainer: LinearLayout,
        val bubbleWrap: LinearLayout,
        val bubble: LinearLayout,
        val senderView: TextView,
        val quoteContainer: LinearLayout,
        val quoteContainerBg: GradientDrawable,
        val quoteBar: View,
        val quoteSenderView: TextView,
        val quoteBodyView: TextView,
        val mediaCard: LinearLayout,
        val mediaCardBg: GradientDrawable,
        val mediaThumbView: ImageView,
        val mediaIconView: ImageView,
        val mediaIconBg: GradientDrawable,
        val mediaLabelView: TextView,
        val mediaDownloadPill: TextView,
        val mediaDownloadPillBg: GradientDrawable,
        val voiceCard: LinearLayout,
        val voiceCardBg: GradientDrawable,
        val voicePlayIcon: ImageView,
        val voicePlayBg: GradientDrawable,
        val waveformRow: LinearLayout,
        val voiceScrubberDot: View,
        val voiceScrubberDotBg: GradientDrawable,
        val waveformBars: List<View>,
        val voiceSpeedPill: TextView,
        val voiceSpeedBg: GradientDrawable,
        val voiceDurationView: TextView,
        val bodyView: TextView,
        val reactionPill: TextView,
        val reactionPillBg: GradientDrawable,
        val starIcon: ImageView,
        val timeView: TextView,
        val tickIcon: ImageView,
        var boundItem: MessageItem? = null,
        var lastBubbleKey: Int = -1
    ) : RecyclerView.ViewHolder(itemRoot)

    private object DiffCallback : DiffUtil.ItemCallback<MessageItem>() {
        override fun areItemsTheSame(oldItem: MessageItem, newItem: MessageItem): Boolean =
            oldItem.stableId == newItem.stableId

        override fun areContentsTheSame(oldItem: MessageItem, newItem: MessageItem): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val VIEW_TYPE_IN = 0
        private const val VIEW_TYPE_OUT = 1
        private const val VOICE_PLAYED_COUNT = 7

        private val WAVEFORM_HEIGHTS_DP = floatArrayOf(
            6f, 11f, 16f, 9f, 20f, 14f, 22f,
            17f, 12f, 19f, 10f, 15f, 8f, 18f,
            13f, 9f, 14f, 7f
        )

        private val COLOR_WALLPAPER_DARK = Color.parseColor("#0B141A")
        private val COLOR_DATE_PILL_DARK = Color.parseColor("#182229")
        private val COLOR_IN_DARK = Color.parseColor("#202C33")
        private val COLOR_OUT_DARK = Color.parseColor("#005C4B")
        private val COLOR_QUOTE_DARK = Color.parseColor("#182229")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_BLUE_DARK = Color.parseColor("#53BDEB")
        private val COLOR_LINK_DARK = Color.parseColor("#58A6FF")
        private val COLOR_CODE_BG_DARK = Color.parseColor("#2A323A")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")
        private val COLOR_UNPLAYED_BAR_DARK = Color.parseColor("#8696A0")
        private val COLOR_UNPLAYED_BAR_LIGHT = Color.parseColor("#B0BAC0")
        private val COLOR_HAIRLINE_DARK = Color.parseColor("#2F3E46")

        private val COLOR_IN_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_OUT_LIGHT = Color.parseColor("#D9FDD3")
        private val COLOR_QUOTE_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_BLUE_LIGHT = Color.parseColor("#027EB5")
        private val COLOR_CODE_BG_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
        private val COLOR_HAIRLINE_LIGHT = Color.parseColor("#DCE2E6")

        private val COLOR_DANGER = Color.parseColor("#EA4335")
        private val COLOR_DANGER_LIGHT = Color.parseColor("#EA0038")

        private fun dp(context: Context, dp: Float): Int =
            FocusMemoryController.dpToPx(context, dp).toInt()
    }
}
