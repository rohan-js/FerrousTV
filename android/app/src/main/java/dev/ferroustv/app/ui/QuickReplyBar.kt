package dev.ferroustv.app.ui

import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.ferroustv.app.R
import org.json.JSONArray

/**
 * Permanent editable horizontal living-room quick-reply chip strip (Google Stitch × zapfast).
 * Crisp rounded pill chips with hairline borders, focused emerald ring, Dark/Light support,
 * and a trailing Edit pill using `R.drawable.ic_edit`.
 */
class QuickReplyBar @JvmOverloads constructor(
    context: Context,
    private val focusMemory: FocusMemoryController = FocusMemoryController(),
    private val onReplySelected: (String) -> Unit = {},
    private val onRepliesUpdated: (List<String>) -> Unit = {}
) : HorizontalScrollView(context) {

    private val chipRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var replies: MutableList<String> = DEFAULT_REPLIES.toMutableList()
    private var isLightTheme: Boolean = false

    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        clipChildren = false
        clipToPadding = false
        replies = loadReplies()
        addView(chipRow)
        rebuildChips()
    }

    fun setReplies(newReplies: List<String>) {
        replies = if (newReplies.isEmpty()) DEFAULT_REPLIES.toMutableList() else newReplies.toMutableList()
        saveReplies(replies)
        rebuildChips()
    }

    private fun loadReplies(): MutableList<String> {
        val raw = prefs.getString(KEY_REPLIES_JSON, null) ?: return DEFAULT_REPLIES.toMutableList()
        return try {
            val array = JSONArray(raw)
            val loaded = mutableListOf<String>()
            for (i in 0 until array.length()) {
                val item = array.optString(i).trim()
                if (item.isNotEmpty()) {
                    loaded.add(item)
                }
            }
            if (loaded.isEmpty()) DEFAULT_REPLIES.toMutableList() else loaded
        } catch (_: Exception) {
            DEFAULT_REPLIES.toMutableList()
        }
    }

    private fun saveReplies(list: List<String>) {
        val array = JSONArray()
        list.forEach { array.put(it) }
        prefs.edit().putString(KEY_REPLIES_JSON, array.toString()).apply()
    }

    fun getReplies(): List<String> = replies.toList()

    fun setLightTheme(light: Boolean) {
        if (isLightTheme != light) {
            isLightTheme = light
            rebuildChips()
        }
    }

    fun applyTheme(isLight: Boolean) {
        setLightTheme(isLight)
    }

    private fun rebuildChips() {
        val hadFocus = chipRow.hasFocus()
        val focusedIndex = if (hadFocus) {
            (0 until chipRow.childCount).firstOrNull { chipRow.getChildAt(it).hasFocus() } ?: -1
        } else {
            -1
        }
        chipRow.removeAllViews()
        val accentColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_ACCENT_DARK
        val focusRingColor = if (isLightTheme) COLOR_ACCENT_LIGHT else COLOR_FOCUS_RING
        val surfaceColor = if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_SURFACE_DARK
        val borderColor = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val textColor = if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK

        replies.forEachIndexed { index, reply ->
            val chip = createChip(reply, surfaceColor, borderColor, textColor, focusRingColor, index.toLong()) {
                onReplySelected(reply)
            }
            chipRow.addView(chip)
        }

        // Trailing Edit pill with crisp ic_edit VectorDrawable (no emoji)
        val editBg = FocusMemoryController.createPillBackground(
            ctx = context,
            fillColor = surfaceColor,
            strokeColor = borderColor,
            strokeWidthDp = 1f,
            focusedStrokeColor = focusRingColor
        )
        val editChip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = editBg
            contentDescription = "Edit quick replies"
            setPadding(dp(9f), dp(7f), dp(10f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2f)
                bottomMargin = dp(2f)
                marginStart = dp(2f)
                marginEnd = dp(4f)
            }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_edit)
                setColorFilter(accentColor)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(14f), dp(14f)).apply {
                    marginEnd = dp(4f)
                }
            })
            addView(TextView(context).apply {
                text = "Edit"
                textSize = 11.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(accentColor)
            })
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) {
                    focusMemory.rememberFocus(FocusMemoryController.PaneId.QUICK_REPLIES, EDIT_CHIP_ID)
                }
            }
            setOnClickListener {
                QuickReplyEditorDialog.show(context, replies, isLightTheme) { updated ->
                    setReplies(updated)
                    onRepliesUpdated(updated)
                }
            }
        }
        chipRow.addView(editChip)
        if (hadFocus && chipRow.childCount > 0) {
            val targetIdx = focusedIndex.coerceIn(0, chipRow.childCount - 1)
            val target = chipRow.getChildAt(targetIdx)
            target?.post { target.requestFocus() }
        }
    }

    private fun createChip(
        label: String,
        bgColor: Int,
        borderColor: Int,
        textColor: Int,
        focusRingColor: Int,
        stableId: Long,
        onClick: () -> Unit
    ): TextView {
        val bg = FocusMemoryController.createPillBackground(
            ctx = context,
            fillColor = bgColor,
            strokeColor = borderColor,
            strokeWidthDp = 1f,
            focusedStrokeColor = focusRingColor
        )
        return TextView(context).apply {
            text = label
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textColor)
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = bg
            setPadding(dp(9f), dp(7f), dp(9f), dp(7f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2f)
                bottomMargin = dp(2f)
                marginStart = dp(2f)
                marginEnd = dp(4f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
                if (hasFocus) {
                    focusMemory.rememberFocus(FocusMemoryController.PaneId.QUICK_REPLIES, stableId)
                }
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    object QuickReplyEditorDialog {
        fun show(
            context: Context,
            currentReplies: List<String>,
            isLightTheme: Boolean = (
                context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                ) != Configuration.UI_MODE_NIGHT_YES,
            onSaved: (List<String>) -> Unit
        ) {
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
                setBackgroundColor(if (isLightTheme) COLOR_SURFACE_LIGHT else COLOR_SURFACE_DARK)
                val pad = FocusMemoryController.dpToPx(context, 20f).toInt()
                setPadding(pad, pad, pad, pad)
            }
            val hint = TextView(context).apply {
                text = "One quick reply per line (max 8):"
                textSize = 14f
                setTextColor(
                    if (isLightTheme) COLOR_HINT_LIGHT else COLOR_HINT_DARK
                )
                setPadding(0, 0, 0, FocusMemoryController.dpToPx(context, 8f).toInt())
            }
            val input = EditText(context).apply {
                setText(currentReplies.joinToString("\n"))
                this.hint = "Enter one reply per line"
                setTextColor(if (isLightTheme) COLOR_TEXT_PRIMARY_LIGHT else COLOR_TEXT_PRIMARY_DARK)
                setHintTextColor(if (isLightTheme) COLOR_HINT_LIGHT else COLOR_HINT_DARK)
                minLines = 5
                maxLines = 10
                textSize = 15f
                gravity = Gravity.TOP or Gravity.START
            }
            container.addView(hint)
            container.addView(input)

            AlertDialog.Builder(context)
                .setTitle("Edit Quick Replies")
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    val parsed = input.text.toString()
                        .lines()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .take(8)
                    if (parsed.isNotEmpty()) {
                        onSaved(parsed)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    companion object {
        private const val PREFS_NAME = "ferroustv_quick_replies"
        private const val KEY_REPLIES_JSON = "replies_json"
        private const val EDIT_CHIP_ID = 9001L

        private val COLOR_SURFACE_DARK = Color.parseColor("#202C33")
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_ACCENT_DARK = Color.parseColor("#00A884")
        private val COLOR_FOCUS_RING = Color.parseColor("#25D366")
        private val COLOR_TEXT_PRIMARY_DARK = Color.parseColor("#E9EDEF")

        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#D1D7DB")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_HINT_DARK = Color.parseColor("#B0BEC5")
        private val COLOR_HINT_LIGHT = Color.parseColor("#515F67")

        val DEFAULT_REPLIES = listOf(
            "On my way!",
            "Call me later",
            "OK",
            "Watching TV right now",
            "Thanks!",
            "Be right there"
        )
    }
}
