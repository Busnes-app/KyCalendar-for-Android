package org.kysecurity.calendar.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import java.util.concurrent.ConcurrentHashMap

/** Where wrapped text may break: only between words, never inside one. Pure, tested on the JVM. */
internal object TextBreaks {
    private val joiners = setOf('-', '–', '—', '/')

    /**
     * True when every line but the last ends at a word boundary: the break sits beside a space or
     * after a dash or slash. [lineEnds] are the end offsets of each laid-out line, in order.
     */
    fun onlyBetweenWords(text: String, lineEnds: List<Int>): Boolean = lineEnds.dropLast(1).all { p ->
        p <= 0 || p >= text.length || text[p - 1].isWhitespace() || text[p].isWhitespace() || text[p - 1] in joiners
    }
}

/**
 * How the calendar's text last laid out, by key, so Compose tests can check readability at every
 * font scale (no mid-word breaks, nothing clipped). Only a test turns [recording] on; off, the
 * default in the app, [record] keeps nothing, so the map never grows over a session.
 */
internal object CalendarTextMetrics {
    data class Layout(
        val text: String,
        val lineCount: Int,
        val ellipsized: Boolean,
        val breaksBetweenWords: Boolean,
        /** Overflow that no ellipsis marks: text cut off without a sign. */
        val clipped: Boolean,
    )

    private val layouts = ConcurrentHashMap<String, Layout>()

    @Volatile
    var recording = false
        set(on) {
            field = on
            if (!on) layouts.clear()
        }

    fun record(key: String, text: String, r: TextLayoutResult) {
        if (!recording) return
        val ellipsized = (0 until r.lineCount).any { r.isLineEllipsized(it) }
        layouts[key] = Layout(
            text = text,
            lineCount = r.lineCount,
            ellipsized = ellipsized,
            breaksBetweenWords = TextBreaks.onlyBetweenWords(text, (0 until r.lineCount).map { r.getLineEnd(it) }),
            clipped = !ellipsized && (r.didOverflowWidth || r.didOverflowHeight),
        )
    }

    operator fun get(key: String): Layout? = layouts[key]

    fun startingWith(prefix: String): Map<String, Layout> = layouts.filterKeys { it.startsWith(prefix) }

    fun clear() = layouts.clear()
}

/**
 * Text that wraps only between words: up to [maxLines] lines, and when a word would have to break
 * (a word wider than the space), one line ending in an ellipsis instead. The single line holds only
 * at the width where the word failed: at any other width (an event's lane widening after a sync)
 * the text wraps again and is checked afresh.
 */
@Composable
internal fun WordSafeText(
    text: String,
    style: TextStyle,
    maxLines: Int,
    metricsKey: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    textAlign: TextAlign? = null,
) {
    // The width, in pixels, at which a word last failed to fit; null while the text may wrap.
    var oneLineAt by remember(text, maxLines) { mutableStateOf<Int?>(null) }
    Text(
        text,
        modifier = modifier,
        color = color,
        style = style,
        textAlign = textAlign,
        maxLines = if (oneLineAt != null) 1 else maxLines,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { r ->
            val width = r.layoutInput.constraints.maxWidth
            val at = oneLineAt
            if (at == null) {
                val ends = (0 until r.lineCount).map { r.getLineEnd(it) }
                if (!TextBreaks.onlyBetweenWords(text, ends)) oneLineAt = width
            } else if (at != width) {
                oneLineAt = null
            }
            CalendarTextMetrics.record(metricsKey, text, r)
        },
    )
}
