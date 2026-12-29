package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.ferroustv.app.R

/**
 * Stitch Screen 4 full-pane modal overlay for message reactions & contextual actions.
 *
 * Displays:
 * - Dimmed scrim (`#B3111B21`)
 * - Centered floating reaction pill (`👍`, `❤️`, `😂`, `😮`, `😢`, `🙏`, plus `R.drawable.ic_add`)
 * - Preview of the focused message bubble with emerald glow
 * - Floating `300dp` vertical action menu card with crisp vector icons
 *
 * Traps D-Pad focus inside while visible; BACK / ESCAPE dismisses the overlay.
 */
class MessageActionOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    data class ActionItem(
        val id: String,
        val label: String,
        val iconRes: Int,
        val isDestructive: Boolean = false
    )

    var onReaction: ((String) -> Unit)? = null
    var onAction: ((String) -> Unit)? = null
    var onDismiss: (() -> Unit)? = null

    private val reactionPill: LinearLayout
    private val previewContainer: FrameLayout
    private val previewSenderView: TextView
    private val previewBodyView: TextView
    private val previewTimeView: TextView
    private val menuCard: LinearLayout

    private val reactionButtons = mutableListOf<View>()
    private val actionRows = mutableListOf<Pair<String, LinearLayout>>()
    private val dividerView: View

    private var isLightTheme = false
    private var lastIsOutgoing = false

    private val reactions = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

    private val defaultActions = listOf(
        ActionItem(ACTION_REPLY, "Reply", R.drawable.ic_reply),
        ActionItem(ACTION_FORWARD, "Forward", R.drawable.ic_forward),
        ActionItem(ACTION_STAR, "Star", R.drawable.ic_nav_star),
        ActionItem(ACTION_PIN, "Pin", R.drawable.ic_pin),
        ActionItem(ACTION_EDIT, "Edit", R.drawable.ic_edit),
        ActionItem(ACTION_INFO, "Message info", R.drawable.ic_info),
        ActionItem(ACTION_DELETE, "Delete for me", R.drawable.ic_delete, isDestructive = true)
    )

    init {
        visibility = View.GONE
        isClickable = true
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        setBackgroundColor(Color.parseColor("#B3111B21"))
        setOnClickListener { dismiss() }

        val contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setOnClickListener { /* consume click inside card stack */ }
        }

        // 1. Reaction pill
        reactionPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val hPad = FocusMemoryController.dpToPxInt(context, 10f)
            val vPad = FocusMemoryController.dpToPxInt(context, 6f)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = FocusMemoryController.dpToPx(context, 10f)
            clipChildren = false
            clipToPadding = false
        }

        val reactSize = FocusMemoryController.dpToPxInt(context, 42f)
        val reactMargin = FocusMemoryController.dpToPxInt(context, 2f)

        for (emoji in reactions) {
            val btn = TextView(context).apply {
                id = View.generateViewId()
                text = emoji
                textSize = 20f
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setOnClickListener {
                    onReaction?.invoke(emoji)
                    hide()
                }
                setOnFocusChangeListener { v, hasFocus ->
                    FocusMemoryController.applyFocusAnimation(v, hasFocus)
                }
            }
            val lp = LinearLayout.LayoutParams(reactSize, reactSize).apply {
                marginStart = reactMargin
                marginEnd = reactMargin
            }
            reactionPill.addView(btn, lp)
            reactionButtons.add(btn)
        }

        val addBtn = ImageView(context).apply {
            id = View.generateViewId()
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isFocusable = true
            isClickable = true
            contentDescription = "More reactions"
            val pad = FocusMemoryController.dpToPxInt(context, 9f)
            setPadding(pad, pad, pad, pad)
            setOnClickListener {
                onReaction?.invoke("+")
                hide()
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }
        val addLp = LinearLayout.LayoutParams(reactSize, reactSize).apply {
            marginStart = reactMargin
            marginEnd = reactMargin
        }
        reactionPill.addView(addBtn, addLp)
        reactionButtons.add(addBtn)

        contentColumn.addView(reactionPill)

        // 2. Message bubble preview with emerald glow
        previewContainer = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            val lp = LinearLayout.LayoutParams(
                FocusMemoryController.dpToPxInt(context, 360f),
                LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = FocusMemoryController.dpToPxInt(context, 14f)
                bottomMargin = FocusMemoryController.dpToPxInt(context, 14f)
            }
            layoutParams = lp
            val hPad = FocusMemoryController.dpToPxInt(context, 16f)
            val vPad = FocusMemoryController.dpToPxInt(context, 12f)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = FocusMemoryController.dpToPx(context, 14f)
        }

        val previewInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        previewSenderView = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        previewBodyView = TextView(context).apply {
            textSize = 15f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        previewTimeView = TextView(context).apply {
            textSize = 11f
            gravity = Gravity.END
            fontFeatureSettings = "tnum"
            val lp = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = FocusMemoryController.dpToPxInt(context, 4f)
            }
            layoutParams = lp
        }
        previewInner.addView(previewSenderView)
        previewInner.addView(previewBodyView)
        previewInner.addView(previewTimeView)
        previewContainer.addView(previewInner)
        contentColumn.addView(previewContainer)

        // 3. Floating 300dp vertical action menu card
        menuCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val vPad = FocusMemoryController.dpToPxInt(context, 8f)
            setPadding(0, vPad, 0, vPad)
            elevation = FocusMemoryController.dpToPx(context, 12f)
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                FocusMemoryController.dpToPxInt(context, 300f),
                LayoutParams.WRAP_CONTENT
            )
        }

        dividerView = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                FocusMemoryController.dpToPxInt(context, 1f).coerceAtLeast(1)
            ).apply {
                topMargin = FocusMemoryController.dpToPxInt(context, 6f)
                bottomMargin = FocusMemoryController.dpToPxInt(context, 6f)
                marginStart = FocusMemoryController.dpToPxInt(context, 14f)
                marginEnd = FocusMemoryController.dpToPxInt(context, 14f)
            }
        }

        defaultActions.forEach { item ->
            if (item.isDestructive) {
                menuCard.addView(dividerView)
            }
            val row = buildActionRow(item)
            actionRows.add(item.id to row)
            menuCard.addView(row)
        }

        contentColumn.addView(menuCard)
        val overlayScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            clipChildren = true
            clipToPadding = true
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        val scrollInner = FrameLayout(context).apply {
            clipChildren = false
            clipToPadding = false
            val padV = FocusMemoryController.dpToPxInt(context, 16f)
            setPadding(0, padV, 0, padV)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        scrollInner.addView(contentColumn)
        overlayScroll.addView(scrollInner)
        addView(overlayScroll)

        wireFocusTrap()
        applyTheme(false)
    }

    fun show(
        messageText: String,
        senderLabel: String? = null,
        timeText: String = "",
        isOutgoing: Boolean = false,
        isStarred: Boolean = false,
        isPinned: Boolean = false,
        canEdit: Boolean = false
    ) {
        lastIsOutgoing = isOutgoing
        if (senderLabel.isNullOrBlank()) {
            previewSenderView.visibility = View.GONE
        } else {
            previewSenderView.text = senderLabel
            previewSenderView.visibility = View.VISIBLE
        }
        previewBodyView.text = messageText
        previewTimeView.text = timeText
        previewTimeView.visibility = if (timeText.isBlank()) View.GONE else View.VISIBLE

        updateActionLabel(ACTION_STAR, if (isStarred) "Unstar" else "Star")
        updateActionLabel(ACTION_PIN, if (isPinned) "Unpin" else "Pin")
        setActionVisible(ACTION_EDIT, canEdit)

        applyTheme(isLightTheme)
        visibility = View.VISIBLE

        post {
            val firstAction = actionRows.firstOrNull { it.second.visibility == View.VISIBLE }?.second
            (firstAction ?: reactionButtons.firstOrNull())?.requestFocus()
        }
    }

    fun hide() {
        visibility = View.GONE
    }

    fun dismiss() {
        hide()
        onDismiss?.invoke()
    }

    fun applyTheme(isLight: Boolean) {
        isLightTheme = isLight
        val cardBg = Color.parseColor(if (isLight) "#FFFFFF" else "#1F2C34")
        val cardBorder = Color.parseColor(if (isLight) "#D1D7DB" else "#2A3942")
        val textPrimary = Color.parseColor(if (isLight) "#111B21" else "#E9EDEF")
        val textSecondary = Color.parseColor(if (isLight) "#667781" else "#8696A0")
        val danger = Color.parseColor(if (isLight) "#EA0038" else "#EA4335")
        val accent = Color.parseColor(if (isLight) "#008069" else "#00A884")
        val focusRing = Color.parseColor(if (isLight) "#008069" else "#25D366")
        val dividerColor = Color.parseColor(if (isLight) "#E9EDEF" else "#2A3942")

        // Reaction pill background
        reactionPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = FocusMemoryController.dpToPx(context, 999f)
            setColor(cardBg)
            setStroke(FocusMemoryController.dpToPxInt(context, 1f), cardBorder)
        }

        // Reaction button backgrounds
        reactionButtons.forEachIndexed { idx, btn ->
            val normal = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
            val focused = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(0x28, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setStroke(FocusMemoryController.dpToPxInt(context, 2f), focusRing)
            }
            btn.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(), normal)
            }
            if (idx == reactionButtons.lastIndex && btn is ImageView) {
                btn.setImageDrawable(
                    FocusMemoryController.tintedIcon(context, R.drawable.ic_add, textPrimary, 20f)
                )
            }
        }

        // Message preview bubble with emerald glow stroke
        val bubbleFill = when {
            lastIsOutgoing && isLight -> Color.parseColor("#D9FDD3")
            lastIsOutgoing && !isLight -> Color.parseColor("#005C4B")
            !lastIsOutgoing && isLight -> Color.parseColor("#FFFFFF")
            else -> Color.parseColor("#202C33")
        }
        val radius = FocusMemoryController.dpToPx(context, 12f)
        previewContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(bubbleFill)
            setStroke(FocusMemoryController.dpToPxInt(context, 2f), focusRing)
        }
        previewSenderView.setTextColor(accent)
        previewBodyView.setTextColor(textPrimary)
        previewTimeView.setTextColor(textSecondary)

        // Menu card
        menuCard.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = FocusMemoryController.dpToPx(context, 14f)
            setColor(cardBg)
            setStroke(FocusMemoryController.dpToPxInt(context, 1f), cardBorder)
        }
        dividerView.setBackgroundColor(dividerColor)

        val focusFill = Color.argb(0x22, Color.red(accent), Color.green(accent), Color.blue(accent))
        actionRows.forEach { (id, row) ->
            val item = defaultActions.first { it.id == id }
            val tint = if (item.isDestructive) danger else textPrimary
            val iconColor = if (item.isDestructive) danger else textSecondary
            val icon = row.findViewWithTag<ImageView>("icon")
            val label = row.findViewWithTag<TextView>("label")
            icon?.setImageDrawable(
                FocusMemoryController.tintedIcon(context, item.iconRes, iconColor, 20f)
            )
            label?.setTextColor(tint)

            val normal = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = FocusMemoryController.dpToPx(context, 8f)
                setColor(Color.TRANSPARENT)
            }
            val focused = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = FocusMemoryController.dpToPx(context, 8f)
                setColor(focusFill)
                setStroke(
                    FocusMemoryController.dpToPxInt(context, 2f),
                    if (item.isDestructive) danger else focusRing
                )
            }
            row.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(), normal)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (visibility != View.VISIBLE) return super.dispatchKeyEvent(event)

        if (event.action == KeyEvent.ACTION_UP &&
            (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE)
        ) {
            dismiss()
            return true
        }

        if (event.action == KeyEvent.ACTION_DOWN) {
            val current = findFocus()
            val reactIdx = reactionButtons.indexOf(current)
            val visibleRows = actionRows.map { it.second }.filter { it.visibility == View.VISIBLE }
            val rowIdx = visibleRows.indexOf(current)

            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (reactIdx >= 0) {
                        val prev = if (reactIdx == 0) reactionButtons.lastIndex else reactIdx - 1
                        reactionButtons[prev].requestFocus()
                    } else if (current == null) {
                        (visibleRows.firstOrNull() ?: reactionButtons.firstOrNull())?.requestFocus()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (reactIdx >= 0) {
                        val next = if (reactIdx == reactionButtons.lastIndex) 0 else reactIdx + 1
                        reactionButtons[next].requestFocus()
                    } else if (current == null) {
                        (visibleRows.firstOrNull() ?: reactionButtons.firstOrNull())?.requestFocus()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (reactIdx >= 0) {
                        visibleRows.firstOrNull()?.requestFocus()
                    } else if (rowIdx >= 0) {
                        if (rowIdx == visibleRows.lastIndex) {
                            reactionButtons.firstOrNull()?.requestFocus()
                        } else {
                            visibleRows[rowIdx + 1].requestFocus()
                        }
                    } else {
                        (visibleRows.firstOrNull() ?: reactionButtons.firstOrNull())?.requestFocus()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (rowIdx == 0) {
                        reactionButtons.firstOrNull()?.requestFocus()
                    } else if (rowIdx > 0) {
                        visibleRows[rowIdx - 1].requestFocus()
                    } else if (reactIdx >= 0) {
                        visibleRows.lastOrNull()?.requestFocus()
                    } else {
                        (visibleRows.firstOrNull() ?: reactionButtons.firstOrNull())?.requestFocus()
                    }
                    return true
                }
            }
        }

        return super.dispatchKeyEvent(event)
    }

    private fun buildActionRow(item: ActionItem): LinearLayout {
        val row = LinearLayout(context).apply {
            id = View.generateViewId()
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            val hPad = FocusMemoryController.dpToPxInt(context, 14f)
            val vPad = FocusMemoryController.dpToPxInt(context, 10f)
            setPadding(hPad, vPad, hPad, vPad)
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = FocusMemoryController.dpToPxInt(context, 8f)
                marginEnd = FocusMemoryController.dpToPxInt(context, 8f)
                topMargin = FocusMemoryController.dpToPxInt(context, 2f)
                bottomMargin = FocusMemoryController.dpToPxInt(context, 2f)
            }
            setOnClickListener {
                onAction?.invoke(item.id)
                hide()
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
        }

        val iconSize = FocusMemoryController.dpToPxInt(context, 20f)
        val icon = ImageView(context).apply {
            tag = "icon"
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        row.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))

        val label = TextView(context).apply {
            tag = "label"
            text = item.label
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = FocusMemoryController.dpToPxInt(context, 14f)
            }
        }
        row.addView(label)

        return row
    }

    private fun updateActionLabel(actionId: String, newLabel: String) {
        val row = actionRows.firstOrNull { it.first == actionId }?.second ?: return
        row.findViewWithTag<TextView>("label")?.text = newLabel
    }

    private fun setActionVisible(actionId: String, visible: Boolean) {
        val row = actionRows.firstOrNull { it.first == actionId }?.second ?: return
        row.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun wireFocusTrap() {
        reactionButtons.forEachIndexed { idx, view ->
            val prevId = reactionButtons[if (idx == 0) reactionButtons.lastIndex else idx - 1].id
            val nextId = reactionButtons[if (idx == reactionButtons.lastIndex) 0 else idx + 1].id
            view.nextFocusLeftId = prevId
            view.nextFocusRightId = nextId
        }
    }

    companion object {
        const val ACTION_REPLY = "reply"
        const val ACTION_FORWARD = "forward"
        const val ACTION_STAR = "star"
        const val ACTION_PIN = "pin"
        const val ACTION_EDIT = "edit"
        const val ACTION_INFO = "info"
        const val ACTION_DELETE = "delete"
    }
}
