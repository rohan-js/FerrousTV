package dev.ferroustv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.BulletSpan
import android.text.style.ForegroundColorSpan
import android.text.style.QuoteSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import androidx.core.content.ContextCompat
import dev.ferroustv.app.R

/**
 * Converts structured markup spans produced by the Rust engine into native Android
 * [SpannableStringBuilder] instances without regex parsing on the UI thread.
 */
object SpanFormatter {

    enum class SpanKind {
        BOLD,
        ITALIC,
        STRIKE,
        MONO,
        CODE_BLOCK,
        QUOTE,
        BULLET,
        URL,
        MENTION,
        PHONE,
        EMAIL;

        companion object {
            fun fromWireName(name: String): SpanKind? = when (name.lowercase()) {
                "bold" -> BOLD
                "italic" -> ITALIC
                "strike", "strikethrough" -> STRIKE
                "mono", "monospace" -> MONO
                "codeblock", "code_block", "code" -> CODE_BLOCK
                "quote", "blockquote" -> QUOTE
                "bullet", "list_item" -> BULLET
                "url", "link" -> URL
                "mention" -> MENTION
                "phone" -> PHONE
                "email" -> EMAIL
                else -> null
            }
        }
    }

    /**
     * Wire descriptor matching the Rust `markup::Span` output.
     * Offsets are UTF-16 code unit indices into [text].
     */
    data class MarkupSpan(
        val kind: SpanKind,
        val start: Int,
        val end: Int,
        val payload: String? = null
    )

    @JvmStatic
    @JvmOverloads
    fun format(
        context: Context,
        text: String,
        spans: List<MarkupSpan>,
        accentColor: Int = ContextCompat.getColor(context, R.color.ferrous_accent),
        quoteColor: Int = accentColor,
        codeBackgroundColor: Int = Color.parseColor("#2A323A"),
        linkColor: Int = Color.parseColor("#58A6FF")
    ): SpannableStringBuilder {
        val builder = SpannableStringBuilder(text)
        val length = builder.length
        if (length == 0) return builder
        if (spans.isEmpty()) {
            return formatInlineWhatsApp(text, codeBackgroundColor)
        }

        val bulletGap = FocusMemoryController.dpToPx(context, 10f).toInt()

        for (span in spans) {
            val start = span.start.coerceIn(0, length)
            val end = span.end.coerceIn(start, length)
            if (start == end) continue

            val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            when (span.kind) {
                SpanKind.BOLD -> {
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, flags)
                }
                SpanKind.ITALIC -> {
                    builder.setSpan(StyleSpan(Typeface.ITALIC), start, end, flags)
                }
                SpanKind.STRIKE -> {
                    builder.setSpan(StrikethroughSpan(), start, end, flags)
                }
                SpanKind.MONO -> {
                    builder.setSpan(TypefaceSpan("monospace"), start, end, flags)
                    builder.setSpan(BackgroundColorSpan(codeBackgroundColor), start, end, flags)
                }
                SpanKind.CODE_BLOCK -> {
                    builder.setSpan(TypefaceSpan("monospace"), start, end, flags)
                    builder.setSpan(BackgroundColorSpan(codeBackgroundColor), start, end, flags)
                }
                SpanKind.QUOTE -> {
                    builder.setSpan(QuoteSpan(quoteColor), start, end, flags)
                    builder.setSpan(StyleSpan(Typeface.ITALIC), start, end, flags)
                }
                SpanKind.BULLET -> {
                    builder.setSpan(BulletSpan(bulletGap, accentColor), start, end, flags)
                }
                SpanKind.URL -> {
                    val target = span.payload ?: text.substring(start, end)
                    builder.setSpan(URLSpan(target), start, end, flags)
                    builder.setSpan(ForegroundColorSpan(linkColor), start, end, flags)
                }
                SpanKind.MENTION -> {
                    builder.setSpan(ForegroundColorSpan(accentColor), start, end, flags)
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, flags)
                }
                SpanKind.PHONE -> {
                    val phone = span.payload ?: text.substring(start, end)
                    builder.setSpan(URLSpan("tel:$phone"), start, end, flags)
                    builder.setSpan(ForegroundColorSpan(linkColor), start, end, flags)
                }
                SpanKind.EMAIL -> {
                    val email = span.payload ?: text.substring(start, end)
                    builder.setSpan(URLSpan("mailto:$email"), start, end, flags)
                    builder.setSpan(ForegroundColorSpan(linkColor), start, end, flags)
                }
            }
        }
        return builder
    }

    /**
     * Lightweight single-pass fallback formatter for WhatsApp `*bold*`, `_italic_`,
     * `~strike~`, and `` `mono` `` when the wire frame carries no precomputed spans.
     */
    private fun formatInlineWhatsApp(text: String, codeBackgroundColor: Int): SpannableStringBuilder {
        if (!text.contains('*') && !text.contains('_') && !text.contains('~') && !text.contains('`')) {
            return SpannableStringBuilder(text)
        }
        val out = SpannableStringBuilder()
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (ch == '*' || ch == '_' || ch == '~' || ch == '`') {
                val close = text.indexOf(ch, i + 1)
                val validBoundaries = if (ch == '_') {
                    val prevOk = i == 0 || !text[i - 1].isLetterOrDigit()
                    val nextOk = close != -1 && (close == n - 1 || !text[close + 1].isLetterOrDigit())
                    prevOk && nextOk
                } else {
                    true
                }
                if (validBoundaries && close > i + 1 && !text[i + 1].isWhitespace() && !text[close - 1].isWhitespace()) {
                    val inner = text.substring(i + 1, close)
                    if (!inner.contains('\n')) {
                        val start = out.length
                        out.append(inner)
                        val end = out.length
                        val flags = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        when (ch) {
                            '*' -> out.setSpan(StyleSpan(Typeface.BOLD), start, end, flags)
                            '_' -> out.setSpan(StyleSpan(Typeface.ITALIC), start, end, flags)
                            '~' -> out.setSpan(StrikethroughSpan(), start, end, flags)
                            '`' -> {
                                out.setSpan(TypefaceSpan("monospace"), start, end, flags)
                                out.setSpan(BackgroundColorSpan(codeBackgroundColor), start, end, flags)
                            }
                        }
                        i = close + 1
                        continue
                    }
                }
            }
            out.append(ch)
            i++
        }
        return out
    }
}
