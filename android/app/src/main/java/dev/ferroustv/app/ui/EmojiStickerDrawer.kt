package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.ferroustv.app.R

/**
 * Native system COLRv1 emoji grid with keyword search pill (`ic_search`),
 * category tabs, crisp rounded tiles, and Dark/Light theme support (Google Stitch Screen 9 × zapfast).
 */
class EmojiStickerDrawer @JvmOverloads constructor(
    context: Context,
    private val onEmojiSelected: (String) -> Unit = {},
    private val onStickerPlaceholderSelected: (String) -> Unit = {},
    private val onClose: () -> Unit = {}
) : LinearLayout(context) {

    private data class EmojiEntry(val glyph: String, val keywords: String, val category: String)

    private val categories = listOf("All", "Smileys", "Gestures", "Hearts", "Fun")

    private val catalog = listOf(
        EmojiEntry("👍", "thumbs up ok yes good", "Gestures"),
        EmojiEntry("❤️", "heart love red", "Hearts"),
        EmojiEntry("😂", "laugh funny lol tears", "Smileys"),
        EmojiEntry("😮", "wow surprised gasp", "Smileys"),
        EmojiEntry("😢", "sad cry tear", "Smileys"),
        EmojiEntry("🙏", "thanks please pray namaste", "Gestures"),
        EmojiEntry("🔥", "fire lit hot", "Fun"),
        EmojiEntry("🎉", "party celebrate confetti", "Fun"),
        EmojiEntry("😊", "smile happy warm", "Smileys"),
        EmojiEntry("😍", "love eyes adore", "Hearts"),
        EmojiEntry("🤔", "think hmm question", "Smileys"),
        EmojiEntry("👏", "clap applause bravo", "Gestures"),
        EmojiEntry("🚀", "rocket launch fast", "Fun"),
        EmojiEntry("✅", "check done ok", "Fun"),
        EmojiEntry("📺", "tv television watch", "Fun"),
        EmojiEntry("☕", "coffee tea break", "Fun"),
        EmojiEntry("🍿", "popcorn movie watch", "Fun"),
        EmojiEntry("🎵", "music song audio", "Fun"),
        EmojiEntry("😎", "cool sunglasses", "Smileys"),
        EmojiEntry("💯", "hundred perfect", "Hearts"),
        EmojiEntry("🤝", "handshake deal agree", "Gestures"),
        EmojiEntry("👋", "wave hello hi bye", "Gestures"),
        EmojiEntry("⭐", "star favorite", "Hearts"),
        EmojiEntry("🥳", "party celebration birthday", "Fun")
    )

    private val searchPill = LinearLayout(context)
    private val searchIcon = ImageView(context)
    private val searchInput: EditText
    private val closeBtn = FrameLayout(context)
    private val closeIcon = ImageView(context)
    private val categoryRow = LinearLayout(context)
    private val emojiGrid = GridLayout(context).apply {
        columnCount = 8
        clipChildren = false
        clipToPadding = false
        setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
    }
    private val tilePool = mutableListOf<TileHolder>()
    private val emptyGridView = TextView(context)
    private val shelfTitle = TextView(context)

    private data class TileHolder(
        val view: TextView,
        val bg: GradientDrawable,
        var glyph: String = ""
    )

    private var activeCategory = "All"
    private var isLightTheme = false

    init {
        orientation = VERTICAL
        setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        clipChildren = false
        clipToPadding = false

        // Search pill + Close icon button
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10f)
            }
        }

        searchPill.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(12f), dp(4f), dp(12f), dp(4f))
            layoutParams = LayoutParams(0, dp(40f), 1f).apply {
                marginEnd = dp(10f)
            }
        }
        searchIcon.apply {
            setImageResource(R.drawable.ic_search)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LayoutParams(dp(18f), dp(18f)).apply {
                marginEnd = dp(8f)
            }
        }
        searchInput = EditText(context).apply {
            hint = "Search emoji (happy, heart, tv)…"
            setSingleLine(true)
            textSize = 13f
            background = null
            setPadding(0, 0, 0, 0)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    renderGrid(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        searchPill.addView(searchIcon)
        searchPill.addView(searchInput)

        closeBtn.apply {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            clipChildren = false
            clipToPadding = false
            contentDescription = "Close emoji drawer"
            layoutParams = LayoutParams(dp(38f), dp(38f))
            setOnClickListener { onClose() }
        }
        closeIcon.apply {
            setImageResource(R.drawable.ic_close)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
        }
        closeBtn.addView(closeIcon)

        header.addView(searchPill)
        header.addView(closeBtn)
        addView(header)

        // Category icon tabs
        categoryRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8f)
            }
        }
        addView(categoryRow)

        // Emoji grid inside ScrollView (clipChildren = true prevents overlap over tabs/header)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            clipChildren = true
            clipToPadding = true
            setPadding(0, dp(2f), 0, dp(2f))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
        }
        emptyGridView.apply {
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(12f), dp(28f), dp(12f), dp(28f))
            layoutParams = GridLayout.LayoutParams(
                GridLayout.spec(0),
                GridLayout.spec(0, emojiGrid.columnCount, GridLayout.FILL)
            ).apply {
                width = LayoutParams.MATCH_PARENT
                height = LayoutParams.WRAP_CONTENT
            }
        }
        scroll.addView(emojiGrid)
        addView(scroll)

        // Honest stickers caption (no fake literal "[Favorites]" buttons)
        shelfTitle.apply {
            text = "Stickers coming soon"
            textSize = 11f
            setTypeface(typeface, Typeface.NORMAL)
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8f)
                bottomMargin = dp(2f)
            }
        }
        addView(shelfTitle)

        applyTheme(false)
    }

    fun applyTheme(isLight: Boolean) {
        isLightTheme = isLight
        val surface = if (isLight) COLOR_SURFACE_LIGHT else COLOR_SURFACE_DARK
        val elevated = if (isLight) COLOR_ELEVATED_LIGHT else COLOR_ELEVATED_DARK
        val border = if (isLight) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val primary = if (isLight) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK
        val secondary = if (isLight) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val focusRing = if (isLight) COLOR_FOCUS_RING_LIGHT else COLOR_FOCUS_RING_DARK

        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16f).toFloat()
            setColor(surface)
            setStroke(dp(1f), border)
        }
        elevation = dp(12f).toFloat()

        searchPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20f).toFloat()
            setColor(elevated)
            setStroke(dp(1f), border)
        }
        searchIcon.setColorFilter(secondary)
        searchInput.setTextColor(primary)
        searchInput.setHintTextColor(secondary)

        val focusStrokePx = dp(2f)
        val closeBg = FocusMemoryController.createFocusableBackground(context, elevated, 19f).apply {
            setStroke(dp(1f), border)
        }
        closeBtn.background = wrapWithStrokeInset(closeBg, focusStrokePx)
        closeIcon.setColorFilter(primary)
        closeBtn.setOnFocusChangeListener { v, hasFocus ->
            FocusMemoryController.applyFocusAnimation(v, hasFocus, closeBg, focusRing)
            if (hasFocus) bgSetStroke(closeBg, focusStrokePx, focusRing) else bgSetStroke(closeBg, dp(1f), border)
        }

        shelfTitle.setTextColor(secondary)

        rebuildCategoryTabs()
        renderGrid(searchInput.text?.toString().orEmpty())
    }

    override fun requestFocus(direction: Int, previouslyFocusedRect: Rect?): Boolean {
        val firstTile = if (emojiGrid.childCount > 0) emojiGrid.getChildAt(0) else null
        if (firstTile != null && firstTile.isFocusable && firstTile.requestFocus(direction, previouslyFocusedRect)) {
            return true
        }
        return searchInput.requestFocus(direction, previouslyFocusedRect)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (visibility == View.VISIBLE && event.action == KeyEvent.ACTION_DOWN) {
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                else -> null
            }
            if (direction != null) {
                val focused = findFocus()
                if (focused != null) {
                    val next = FocusFinder.getInstance().findNextFocus(this, focused, direction)
                    if (next == null) {
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun rebuildCategoryTabs() {
        val hadFocus = categoryRow.hasFocus()
        val focusedIndex = if (hadFocus) {
            (0 until categoryRow.childCount).firstOrNull { categoryRow.getChildAt(it).hasFocus() } ?: -1
        } else {
            -1
        }
        categoryRow.removeAllViews()
        val accent = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val focusRing = if (isLightTheme) COLOR_FOCUS_RING_LIGHT else COLOR_FOCUS_RING_DARK
        val onAccent = if (isLightTheme) Color.WHITE else Color.parseColor("#0B141A")
        val elevated = if (isLightTheme) COLOR_ELEVATED_LIGHT else COLOR_ELEVATED_DARK
        val border = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val secondary = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK

        val focusStrokePx = dp(2f)
        for (cat in categories) {
            val selected = cat == activeCategory
            val bg = FocusMemoryController.createFocusableBackground(
                context,
                if (selected) accent else elevated,
                14f
            ).apply {
                if (!selected) setStroke(dp(1f), border)
            }
            val chip = TextView(context).apply {
                text = cat
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (selected) onAccent else secondary)
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                background = wrapWithStrokeInset(bg, focusStrokePx)
                setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6f)
                }
                setOnFocusChangeListener { v, hasFocus ->
                    val chipRing = if (selected) {
                        if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING_DARK
                    } else {
                        focusRing
                    }
                    FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, chipRing)
                    if (hasFocus) {
                        bg.setStroke(focusStrokePx, chipRing)
                    } else if (!selected) {
                        bg.setStroke(dp(1f), border)
                    } else {
                        bg.setStroke(0, Color.TRANSPARENT)
                    }
                }
                setOnClickListener {
                    activeCategory = cat
                    rebuildCategoryTabs()
                    renderGrid(searchInput.text?.toString().orEmpty())
                }
            }
            categoryRow.addView(chip)
        }
        if (hadFocus && categoryRow.childCount > 0) {
            val targetIdx = focusedIndex.coerceIn(0, categoryRow.childCount - 1)
            val target = categoryRow.getChildAt(targetIdx)
            target?.post { target.requestFocus() }
        }
    }

    private fun bgSetStroke(bg: GradientDrawable, widthPx: Int, color: Int) {
        bg.setStroke(widthPx, color)
    }

    private fun wrapWithStrokeInset(drawable: GradientDrawable, strokePx: Int): LayerDrawable {
        val inset = (strokePx / 2).coerceAtLeast(1)
        return LayerDrawable(arrayOf<Drawable>(drawable)).apply {
            setLayerInset(0, inset, inset, inset, inset)
        }
    }

    private fun renderGrid(query: String) {
        val trimmed = query.trim().lowercase()
        val byCategory = if (activeCategory == "All") catalog else catalog.filter { it.category == activeCategory }
        val filtered = if (trimmed.isEmpty()) byCategory else byCategory.filter {
            it.keywords.contains(trimmed) || it.glyph.contains(trimmed)
        }
        val focusRing = if (isLightTheme) COLOR_FOCUS_RING_LIGHT else COLOR_FOCUS_RING_DARK
        val tileBg = if (isLightTheme) COLOR_ELEVATED_LIGHT else COLOR_ELEVATED_DARK
        val border = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val secondary = if (isLightTheme) COLOR_TEXT_SECONDARY_LIGHT else COLOR_TEXT_SECONDARY_DARK
        val focusStrokePx = dp(2f)

        if (filtered.isEmpty()) {
            tilePool.forEach { it.view.visibility = View.GONE }
            emptyGridView.text = if (trimmed.isNotEmpty()) {
                "No emojis match \"${query.trim()}\""
            } else {
                "No emojis found"
            }
            emptyGridView.setTextColor(secondary)
            if (emptyGridView.parent == null) {
                emojiGrid.addView(emptyGridView)
            }
            emptyGridView.visibility = View.VISIBLE
            return
        }

        emptyGridView.visibility = View.GONE
        if (emptyGridView.parent != null) {
            emojiGrid.removeView(emptyGridView)
        }

        // Reuse existing tile views instead of recreating on every keystroke.
        // Tile width 44dp + 4dp margins each side = 52dp * 8 = 416dp (fits cleanly inside 460dp drawer!).
        filtered.forEachIndexed { idx, entry ->
            val holder = if (idx < tilePool.size) {
                tilePool[idx]
            } else {
                val bg = FocusMemoryController.createFocusableBackground(context, tileBg, 10f).apply {
                    setStroke(dp(1f), border)
                }
                lateinit var created: TileHolder
                val tile = TextView(context).apply {
                    textSize = 21f
                    gravity = Gravity.CENTER
                    isFocusable = true
                    isFocusableInTouchMode = false
                    isClickable = true
                    background = wrapWithStrokeInset(bg, focusStrokePx)
                    layoutParams = GridLayout.LayoutParams().apply {
                        width = dp(44f)
                        height = dp(44f)
                        setMargins(dp(4f), dp(4f), dp(4f), dp(4f))
                    }
                    setOnFocusChangeListener { v, hasFocus ->
                        val activeRing = if (isLightTheme) COLOR_FOCUS_RING_LIGHT else COLOR_FOCUS_RING_DARK
                        val activeBorder = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
                        FocusMemoryController.applyFocusAnimation(v, hasFocus, bg, activeRing)
                        if (hasFocus) bg.setStroke(focusStrokePx, activeRing) else bg.setStroke(dp(1f), activeBorder)
                    }
                    setOnClickListener {
                        if (created.glyph.isNotEmpty()) onEmojiSelected(created.glyph)
                    }
                }
                created = TileHolder(tile, bg, entry.glyph)
                tilePool.add(created)
                emojiGrid.addView(tile)
                created
            }
            holder.glyph = entry.glyph
            holder.view.text = entry.glyph
            holder.bg.setColor(tileBg)
            if (holder.view.isFocused) {
                holder.bg.setStroke(focusStrokePx, focusRing)
            } else {
                holder.bg.setStroke(dp(1f), border)
            }
            holder.view.visibility = View.VISIBLE
        }
        for (idx in filtered.size until tilePool.size) {
            tilePool[idx].view.visibility = View.GONE
        }
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        private val COLOR_SURFACE_DARK = Color.parseColor("#111B21")
        private val COLOR_ELEVATED_DARK = Color.parseColor("#202C33")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_FOCUS_RING_DARK = Color.parseColor("#25D366")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")
        private val COLOR_TEXT_SECONDARY_DARK = Color.parseColor("#97A5AE")

        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_ELEVATED_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#E6E9EC")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_FOCUS_RING_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
    }
}
