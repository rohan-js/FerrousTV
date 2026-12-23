package dev.ferroustv.app.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import dev.ferroustv.app.R

/**
 * Multi-account switcher modal showing account avatars, display name/phone number,
 * unread indicator dots, and "Link another WhatsApp number".
 */
class AccountSwitcherDialog @JvmOverloads constructor(
    context: Context,
    private val accounts: List<AccountEntry>,
    private val activeSlot: Int,
    private val onSwitchAccount: (Int) -> Unit,
    private val onLinkAnotherAccount: () -> Unit,
    private val isLightTheme: Boolean = false
) : Dialog(context) {

    data class AccountEntry(
        val slot: Int,
        val displayName: String,
        val phoneNumber: String,
        val initials: String,
        val avatarColor: Int,
        val unreadCount: Int = 0
    )

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val surfaceColor = if (isLightTheme) {
            COLOR_SURFACE_LIGHT
        } else {
            ContextCompat.getColor(context, R.color.ferrous_surface_dark)
        }
        val rowBgColor = if (isLightTheme) {
            COLOR_ROW_LIGHT
        } else {
            ContextCompat.getColor(context, R.color.ferrous_bg_dark)
        }
        val rowActiveColor = if (isLightTheme) {
            COLOR_ROW_ACTIVE_LIGHT
        } else {
            ContextCompat.getColor(context, R.color.ferrous_surface_focused_dark)
        }
        val borderColor = if (isLightTheme) COLOR_BORDER_LIGHT else COLOR_BORDER_DARK
        val primaryTextColor = if (isLightTheme) {
            COLOR_TEXT_PRIMARY_LIGHT
        } else {
            ContextCompat.getColor(context, R.color.ferrous_text_primary_dark)
        }
        val secondaryTextColor = if (isLightTheme) {
            COLOR_TEXT_SECONDARY_LIGHT
        } else {
            ContextCompat.getColor(context, R.color.ferrous_text_secondary_dark)
        }
        val accent = if (isLightTheme) {
            COLOR_ACCENT_LIGHT
        } else {
            ContextCompat.getColor(context, R.color.ferrous_accent)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20f).toFloat()
                setColor(surfaceColor)
                setStroke(dp(1f), borderColor)
            }
            val pad = dp(24f)
            setPadding(pad, pad, pad, pad)
            minimumWidth = dp(420f)
        }

        val title = TextView(context).apply {
            text = "WhatsApp Accounts"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(primaryTextColor)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(18f)
            }
        }
        root.addView(title)

        var firstFocusable: View? = null

        for (account in accounts) {
            val isActive = account.slot == activeSlot
            val rowFill = if (isActive) rowActiveColor else rowBgColor
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                isFocusable = true
                isFocusableInTouchMode = false
                isClickable = true
                background = createInsetFocusBackground(
                    fillColor = rowFill,
                    cornerRadiusDp = 12f,
                    focusStrokeColor = accent
                )
                setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10f)
                }
                setOnFocusChangeListener { v, hasFocus ->
                    FocusMemoryController.applyFocusAnimation(v, hasFocus)
                }
                setOnClickListener {
                    onSwitchAccount(account.slot)
                    dismiss()
                }
            }

            val avatar = TextView(context).apply {
                text = account.initials
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(account.avatarColor)
                }
                layoutParams = LinearLayout.LayoutParams(dp(44f), dp(44f)).apply {
                    marginEnd = dp(12f)
                }
            }
            val meta = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            meta.addView(TextView(context).apply {
                text = if (isActive) "${account.displayName} (Active)" else account.displayName
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryTextColor)
            })
            meta.addView(TextView(context).apply {
                text = account.phoneNumber
                textSize = 13f
                setTextColor(secondaryTextColor)
            })

            val unreadDot = View(context).apply {
                visibility = if (account.unreadCount > 0) View.VISIBLE else View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(ContextCompat.getColor(context, R.color.ferrous_unread_badge))
                }
                layoutParams = LinearLayout.LayoutParams(dp(12f), dp(12f))
            }

            row.addView(avatar)
            row.addView(meta)
            row.addView(unreadDot)
            if (firstFocusable == null) firstFocusable = row
            root.addView(row)
        }

        // Link another WhatsApp number action
        val linkBtn = TextView(context).apply {
            text = "+ Link another WhatsApp number"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(accent)
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            background = createInsetFocusBackground(
                fillColor = rowBgColor,
                cornerRadiusDp = 12f,
                focusStrokeColor = accent
            )
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8f)
            }
            setOnFocusChangeListener { v, hasFocus ->
                FocusMemoryController.applyFocusAnimation(v, hasFocus)
            }
            setOnClickListener {
                onLinkAnotherAccount()
                dismiss()
            }
        }
        root.addView(linkBtn)

        setContentView(root)
        setOnShowListener { firstFocusable?.requestFocus() ?: linkBtn.requestFocus() }
    }

    private fun createInsetFocusBackground(
        fillColor: Int,
        cornerRadiusDp: Float,
        focusStrokeColor: Int
    ): StateListDrawable {
        val radiusPx = FocusMemoryController.dpToPx(context, cornerRadiusDp)
        val focusStrokePx = FocusMemoryController.dpToPxInt(context, 2f)

        val normalDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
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

    private fun dp(dp: Float): Int = FocusMemoryController.dpToPx(context, dp).toInt()

    companion object {
        private val COLOR_BORDER_DARK = Color.parseColor("#2A3942")
        private val COLOR_SURFACE_LIGHT = Color.parseColor("#FFFFFF")
        private val COLOR_ROW_LIGHT = Color.parseColor("#F0F2F5")
        private val COLOR_ROW_ACTIVE_LIGHT = Color.parseColor("#E3F5EE")
        private val COLOR_BORDER_LIGHT = Color.parseColor("#DCE2E6")
        private val COLOR_ACCENT_LIGHT = Color.parseColor("#008069")
        private val COLOR_TEXT_PRIMARY_LIGHT = Color.parseColor("#111B21")
        private val COLOR_TEXT_SECONDARY_LIGHT = Color.parseColor("#515F67")
    }
}
