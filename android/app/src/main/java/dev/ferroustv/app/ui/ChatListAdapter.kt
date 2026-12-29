package dev.ferroustv.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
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
 * Fixed-size, stable-ID RecyclerView adapter for Pane 2 (Chat List).
 * Stitch × zapfast official WhatsApp styling:
 * - 52dp circular tinted initials avatar with #25D366 online ring dot
 * - Bold contact name, tabular timestamp (#00A884 / #008069 when unread)
 * - Vector ic_tick_double (#53BDEB / #027EB5 read) preview prefix
 * - Vector meta icons (ic_pin, ic_nav_star, ic_mute, ic_nav_lock) — zero emojis
 * - Emerald unread badge pill
 * - Left 3dp emerald bar on selected row + crisp 2dp focus ring via FocusMemoryController
 * - Targeted notifyItemChanged(oldPos) / notifyItemChanged(newPos) on selectedChatId change
 */
class ChatListAdapter(
    private val focusMemory: FocusMemoryController,
    private val onChatSelected: (ChatItem) -> Unit,
    private val onChatFocused: (ChatItem) -> Unit = {},
    private val onChatLongPressed: (ChatItem) -> Unit = {}
) : ListAdapter<ChatListAdapter.ChatItem, ChatListAdapter.ChatViewHolder>(DiffCallback) {

    data class ChatItem(
        val stableId: Long,
        val chatId: String,
        val displayName: String,
        val initials: String,
        val avatarColor: Int,
        val snippet: String,
        val timestampLabel: String,
        val unreadCount: Int = 0,
        val isPinned: Boolean = false,
        val isMuted: Boolean = false,
        val isFavorite: Boolean = false,
        val isLocked: Boolean = false,
        val draftText: String? = null,
        val isOnline: Boolean = false,
        val isOutgoingLast: Boolean = false,
        val isReadLast: Boolean = true,
        val avatarBitmap: Bitmap? = null,
        val isGroup: Boolean = false,
        val isChannel: Boolean = false
    )

    var selectedChatId: String? = null
        set(value) {
            val old = field
            if (old == value) return
            field = value
            val list = currentList
            val oldPos = if (old != null) list.indexOfFirst { it.chatId == old } else -1
            val newPos = if (value != null) list.indexOfFirst { it.chatId == value } else -1
            if (oldPos >= 0) notifyItemChanged(oldPos, PAYLOAD_SELECTION)
            if (newPos >= 0) notifyItemChanged(newPos, PAYLOAD_SELECTION)
        }

    var isLightTheme: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = getItem(position).stableId

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChatViewHolder {
        val ctx = parent.context

        val root = FrameLayout(ctx).apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            isLongClickable = true
            clipChildren = false
            clipToPadding = false
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(ctx, 72f)
            ).apply {
                topMargin = dp(ctx, 2f)
                bottomMargin = dp(ctx, 2f)
                marginStart = dp(ctx, 4f)
                marginEnd = dp(ctx, 4f)
            }
        }

        val bgDrawable = FocusMemoryController.createFocusableBackground(ctx, Color.TRANSPARENT, 10f)
        val focusStrokePx = dp(ctx, 2f)
        val bgInsetPx = (focusStrokePx / 2).coerceAtLeast(1)
        val bgLayer = LayerDrawable(arrayOf<Drawable>(bgDrawable)).apply {
            setLayerInset(0, bgInsetPx, bgInsetPx, bgInsetPx, bgInsetPx)
        }
        root.background = bgLayer

        // Left 3dp emerald indicator bar for active/selected chat row
        val selectedBarBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 2f).toFloat()
            setColor(COLOR_ACCENT_DARK)
        }
        val selectedBar = View(ctx).apply {
            background = selectedBarBg
            visibility = View.INVISIBLE
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, 3f),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply {
                topMargin = dp(ctx, 10f)
                bottomMargin = dp(ctx, 10f)
                marginStart = dp(ctx, 4f)
            }
        }
        root.addView(selectedBar)

        val contentRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(ctx, 10f), dp(ctx, 10f), dp(ctx, 10f), dp(ctx, 10f))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 48dp circular avatar (bitmap, vector group/channel icon, or initials) + online dot
        val avatarSizePx = dp(ctx, 48f)
        val avatarFrame = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(avatarSizePx, avatarSizePx).apply {
                marginEnd = dp(ctx, 10f)
            }
        }
        val avatarCircle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
        }
        val avatarText = TextView(ctx).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = avatarCircle
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val avatarIcon = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            visibility = View.GONE
            setPadding(dp(ctx, 11f), dp(ctx, 11f), dp(ctx, 11f), dp(ctx, 11f))
            background = avatarCircle
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        ImageViewCompat.setImageTintList(avatarIcon, ColorStateList.valueOf(Color.WHITE))
        val avatarImage = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val onlineDotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(COLOR_FOCUS_RING)
            setStroke(dp(ctx, 2f), COLOR_PANEL_DARK)
        }
        val onlineDot = View(ctx).apply {
            background = onlineDotBg
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, 12f),
                dp(ctx, 12f),
                Gravity.BOTTOM or Gravity.END
            )
        }
        avatarFrame.addView(avatarText)
        avatarFrame.addView(avatarIcon)
        avatarFrame.addView(avatarImage)
        avatarFrame.addView(onlineDot)
        contentRow.addView(avatarFrame)

        // Text column
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        // Top row: contact name + tabular timestamp
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val nameView = TextView(ctx).apply {
            textSize = 15.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val timeView = TextView(ctx).apply {
            textSize = 11.5f
            maxLines = 1
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(ctx, 6f)
            }
        }
        topRow.addView(nameView)
        topRow.addView(timeView)

        // Bottom row: tick prefix + snippet/draft + vector meta icons + emerald unread pill
        val bottomRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(ctx, 3f)
            }
        }
        val previewTick = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_tick_double)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 15f), dp(ctx, 15f)).apply {
                marginEnd = dp(ctx, 4f)
            }
        }
        val snippetView = TextView(ctx).apply {
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val metaIconsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(ctx, 4f)
            }
        }
        val iconPin = createMetaIcon(ctx, R.drawable.ic_pin)
        val iconStar = createMetaIcon(ctx, R.drawable.ic_nav_star)
        val iconMute = createMetaIcon(ctx, R.drawable.ic_mute)
        val iconLock = createMetaIcon(ctx, R.drawable.ic_nav_lock)
        metaIconsRow.addView(iconPin)
        metaIconsRow.addView(iconStar)
        metaIconsRow.addView(iconMute)
        metaIconsRow.addView(iconLock)

        val unreadBadgeBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 10f).toFloat()
            setColor(COLOR_ACCENT_DARK)
        }
        val unreadBadge = TextView(ctx).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#0B141A"))
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minWidth = dp(ctx, 20f)
            val padH = dp(ctx, 6f)
            setPadding(padH, dp(ctx, 2f), padH, dp(ctx, 2f))
            background = unreadBadgeBg
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(ctx, 6f)
            }
        }

        bottomRow.addView(previewTick)
        bottomRow.addView(snippetView)
        bottomRow.addView(metaIconsRow)
        bottomRow.addView(unreadBadge)

        textCol.addView(topRow)
        textCol.addView(bottomRow)
        contentRow.addView(textCol)
        root.addView(contentRow)

        val holder = ChatViewHolder(
            root = root,
            bgDrawable = bgDrawable,
            selectedBar = selectedBar,
            selectedBarBg = selectedBarBg,
            avatarCircle = avatarCircle,
            avatarText = avatarText,
            avatarIcon = avatarIcon,
            avatarImage = avatarImage,
            onlineDot = onlineDot,
            onlineDotBg = onlineDotBg,
            nameView = nameView,
            timeView = timeView,
            previewTick = previewTick,
            snippetView = snippetView,
            metaIconsRow = metaIconsRow,
            iconPin = iconPin,
            iconStar = iconStar,
            iconMute = iconMute,
            iconLock = iconLock,
            unreadBadge = unreadBadge,
            unreadBadgeBg = unreadBadgeBg
        )

        // Attach listeners once per ViewHolder to avoid per-bind allocations
        root.setOnFocusChangeListener { v, hasFocus ->
            val bound = holder.boundItem ?: return@setOnFocusChangeListener
            val panelColor = if (isLightTheme) COLOR_PANEL_LIGHT else COLOR_PANEL_DARK
            val activeRowColor = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_ACTIVE_ROW_DARK
            val focusRingColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
            val isSelected = bound.chatId == selectedChatId
            val currentFill = if (hasFocus || isSelected) activeRowColor else panelColor
            holder.bgDrawable.setColor(currentFill)
            holder.onlineDotBg.setStroke(dp(v.context, 2f), currentFill)
            FocusMemoryController.applyFocusAnimation(v, hasFocus)
            if (hasFocus) {
                holder.bgDrawable.setStroke(dp(v.context, 2f), focusRingColor)
                focusMemory.rememberFocus(FocusMemoryController.PaneId.CHAT_LIST, bound.stableId)
                onChatFocused(bound)
            } else {
                holder.bgDrawable.setStroke(0, Color.TRANSPARENT)
            }
        }
        root.setOnClickListener {
            holder.boundItem?.let(onChatSelected)
        }
        root.setOnLongClickListener {
            holder.boundItem?.let(onChatLongPressed)
            true
        }
        return holder
    }

    override fun onBindViewHolder(holder: ChatViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SELECTION }) {
            val item = getItem(position)
            holder.boundItem = item
            bindSelectionState(holder, item)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun bindSelectionState(holder: ChatViewHolder, item: ChatItem) {
        val panelColor = if (isLightTheme) COLOR_PANEL_LIGHT else COLOR_PANEL_DARK
        val activeRowColor = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_ACTIVE_ROW_DARK
        val accentColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val focusRingColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val isSelected = item.chatId == selectedChatId
        val hasFocusNow = holder.root.isFocused
        val rowFill = if (isSelected || hasFocusNow) activeRowColor else panelColor
        holder.bgDrawable.setColor(rowFill)
        holder.selectedBarBg.setColor(accentColor)
        holder.selectedBar.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
        holder.onlineDotBg.setStroke(dp(holder.root.context, 2f), rowFill)
        if (hasFocusNow) {
            holder.bgDrawable.setStroke(dp(holder.root.context, 2f), focusRingColor)
        } else {
            holder.bgDrawable.setStroke(0, Color.TRANSPARENT)
        }
    }

    override fun onBindViewHolder(holder: ChatViewHolder, position: Int) {
        val item = getItem(position)
        holder.boundItem = item

        val primaryText = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondaryText = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val accentColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val readTint = if (isLightTheme) READ_TINT_LIGHT else READ_TINT_DARK
        val metaTint = if (isLightTheme) META_TINT_LIGHT else META_TINT_DARK

        bindSelectionState(holder, item)

        // Avatar priority: real bitmap -> vector group/channel icon -> formatted initials
        val bmp = item.avatarBitmap
        if (bmp != null && !bmp.isRecycled) {
            holder.avatarImage.setImageBitmap(bmp)
            holder.avatarImage.visibility = View.VISIBLE
            holder.avatarIcon.visibility = View.GONE
            holder.avatarText.visibility = View.GONE
        } else if (item.isChannel) {
            holder.avatarImage.setImageDrawable(null)
            holder.avatarImage.visibility = View.GONE
            holder.avatarText.visibility = View.GONE
            holder.avatarCircle.setColor(item.avatarColor)
            holder.avatarIcon.setImageResource(R.drawable.ic_tv_channel)
            holder.avatarIcon.visibility = View.VISIBLE
        } else {
            holder.avatarImage.setImageDrawable(null)
            holder.avatarImage.visibility = View.GONE
            val trimmedInitials = item.initials.trim()
            val isDigitsOnly = trimmedInitials.isEmpty() || trimmedInitials.all { it.isDigit() || it == '+' || it == ' ' || it == '-' }
            if (item.isGroup || isDigitsOnly) {
                holder.avatarText.visibility = View.GONE
                holder.avatarCircle.setColor(item.avatarColor)
                holder.avatarIcon.setImageResource(if (item.isGroup) R.drawable.ic_nav_communities else R.drawable.ic_nav_chat)
                holder.avatarIcon.visibility = View.VISIBLE
            } else {
                holder.avatarIcon.visibility = View.GONE
                holder.avatarCircle.setColor(item.avatarColor)
                holder.avatarText.text = trimmedInitials
                holder.avatarText.visibility = View.VISIBLE
            }
        }

        // Show subtle online dot ring
        holder.onlineDot.visibility = if (item.isOnline) View.VISIBLE else View.GONE

        holder.nameView.text = item.displayName
        holder.nameView.setTextColor(primaryText)

        holder.timeView.text = item.timestampLabel
        holder.timeView.setTextColor(if (item.unreadCount > 0) accentColor else secondaryText)

        val hasDraft = !item.draftText.isNullOrBlank()
        if (hasDraft) {
            holder.previewTick.visibility = View.GONE
            holder.snippetView.text = "Draft: ${item.draftText}"
            holder.snippetView.setTextColor(accentColor)
        } else {
            // Vector double-tick prefix only on outgoing last messages
            val showTick = item.isOutgoingLast
            holder.previewTick.visibility = if (showTick) View.VISIBLE else View.GONE
            ImageViewCompat.setImageTintList(
                holder.previewTick,
                if (item.isReadLast) readTint else metaTint
            )
            holder.snippetView.text = item.snippet
            holder.snippetView.setTextColor(secondaryText)
        }

        // Crisp monochrome vector meta icons (no emojis)
        holder.iconPin.visibility = if (item.isPinned) View.VISIBLE else View.GONE
        holder.iconStar.visibility = if (item.isFavorite) View.VISIBLE else View.GONE
        holder.iconMute.visibility = if (item.isMuted) View.VISIBLE else View.GONE
        holder.iconLock.visibility = if (item.isLocked) View.VISIBLE else View.GONE
        ImageViewCompat.setImageTintList(holder.iconPin, metaTint)
        ImageViewCompat.setImageTintList(holder.iconStar, metaTint)
        ImageViewCompat.setImageTintList(holder.iconMute, metaTint)
        ImageViewCompat.setImageTintList(holder.iconLock, metaTint)
        holder.metaIconsRow.visibility =
            if (item.isPinned || item.isFavorite || item.isMuted || item.isLocked) View.VISIBLE else View.GONE

        if (item.unreadCount > 0) {
            holder.unreadBadge.visibility = View.VISIBLE
            holder.unreadBadgeBg.setColor(accentColor)
            holder.unreadBadge.setTextColor(if (isLightTheme) Color.WHITE else COLOR_WALLPAPER_DARK)
            holder.unreadBadge.text = if (item.unreadCount > 99) "99+" else item.unreadCount.toString()
        } else {
            holder.unreadBadge.visibility = View.GONE
        }

        holder.root.contentDescription = "${item.displayName}, ${holder.snippetView.text}"
    }

    private fun createMetaIcon(ctx: Context, drawableRes: Int): ImageView =
        ImageView(ctx).apply {
            setImageResource(drawableRes)
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 14f), dp(ctx, 14f)).apply {
                marginStart = dp(ctx, 3f)
            }
        }

    class ChatViewHolder(
        val root: FrameLayout,
        val bgDrawable: GradientDrawable,
        val selectedBar: View,
        val selectedBarBg: GradientDrawable,
        val avatarCircle: GradientDrawable,
        val avatarText: TextView,
        val avatarIcon: ImageView,
        val avatarImage: ImageView,
        val onlineDot: View,
        val onlineDotBg: GradientDrawable,
        val nameView: TextView,
        val timeView: TextView,
        val previewTick: ImageView,
        val snippetView: TextView,
        val metaIconsRow: LinearLayout,
        val iconPin: ImageView,
        val iconStar: ImageView,
        val iconMute: ImageView,
        val iconLock: ImageView,
        val unreadBadge: TextView,
        val unreadBadgeBg: GradientDrawable,
        var boundItem: ChatItem? = null
    ) : RecyclerView.ViewHolder(root)

    private object DiffCallback : DiffUtil.ItemCallback<ChatItem>() {
        override fun areItemsTheSame(oldItem: ChatItem, newItem: ChatItem): Boolean =
            oldItem.stableId == newItem.stableId

        override fun areContentsTheSame(oldItem: ChatItem, newItem: ChatItem): Boolean =
            oldItem == newItem
    }

    companion object {
        private const val PAYLOAD_SELECTION = "selection"

        private val COLOR_WALLPAPER_DARK = Color.parseColor("#0B141A")
        private val COLOR_PANEL_DARK = Color.parseColor("#111B21")
        private val COLOR_ACTIVE_ROW_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_FOCUS_RING = Color.parseColor("#25D366")
        private val COLOR_READ_BLUE_DARK = Color.parseColor("#53BDEB")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")

        private val COLOR_PANEL_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_SURFACE_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_READ_BLUE_LIGHT = Color.parseColor("#027EB5")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")

        private val READ_TINT_DARK = ColorStateList.valueOf(COLOR_READ_BLUE_DARK)
        private val READ_TINT_LIGHT = ColorStateList.valueOf(COLOR_READ_BLUE_LIGHT)
        private val META_TINT_DARK = ColorStateList.valueOf(COLOR_TEXT_SECONDARY_DARK)
        private val META_TINT_LIGHT = ColorStateList.valueOf(COLOR_TEXT_SECONDARY_LIGHT)

        private fun dp(context: Context, dp: Float): Int =
            FocusMemoryController.dpToPx(context, dp).toInt()
    }
}
