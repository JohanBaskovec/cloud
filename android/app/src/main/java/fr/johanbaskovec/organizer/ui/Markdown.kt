package fr.johanbaskovec.organizer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

// A small Markdown reader for the notes' preview: the parts people use in
// notes (headings, lists, checklists, quotes, code, links, emphasis). The
// website renders full GitHub Markdown; what isn't understood here is shown
// as plain text. Nothing in a note can run: raw HTML stays text.

sealed interface MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock
    data class Paragraph(val text: String) : MdBlock
    /** [task]: null for a plain item, else checked or not; [index]: which checkbox of the note (for [toggleTask]). */
    data class Item(val depth: Int, val marker: String, val task: Boolean?, val index: Int, val text: String) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Code(val text: String) : MdBlock
    data object Rule : MdBlock
}

private val HEADING = Regex("""^\s{0,3}(#{1,6})\s+(.*)$""")
private val ITEM = Regex("""^(\s*)([-*+]|\d+[.)])\s+(?:\[([ xX])\]\s+)?(.*)$""")
private val QUOTE = Regex("""^\s{0,3}>\s?(.*)$""")
private val FENCE_LINE = Regex("""^\s*(`{3,}|~{3,})""")
private val RULE = Regex("""^\s{0,3}([-*_])(\s*\1){2,}\s*$""")

/** The blocks of [text], in order. Checkboxes are counted like [toggleTask] counts them. */
fun parseMarkdown(text: String): List<MdBlock> {
    val blocks = mutableListOf<MdBlock>()
    val lines = text.split("\n")
    var i = 0
    var tasks = 0
    val paragraph = mutableListOf<String>()
    fun endParagraph() {
        if (paragraph.isNotEmpty()) blocks += MdBlock.Paragraph(paragraph.joinToString("\n"))
        paragraph.clear()
    }
    while (i < lines.size) {
        val line = lines[i]
        val fence = FENCE_LINE.find(line)
        if (fence != null) {
            endParagraph()
            val mark = fence.groupValues[1][0]
            val code = mutableListOf<String>()
            i++
            while (i < lines.size && FENCE_LINE.find(lines[i])?.groupValues?.get(1)?.get(0) != mark) code += lines[i++]
            blocks += MdBlock.Code(code.joinToString("\n"))
            i++ // the closing fence
            continue
        }
        when {
            line.isBlank() -> endParagraph()
            RULE.matches(line) -> { endParagraph(); blocks += MdBlock.Rule }
            HEADING.matches(line) -> {
                endParagraph()
                val m = HEADING.find(line)!!
                blocks += MdBlock.Heading(m.groupValues[1].length, m.groupValues[2].trimEnd().trimEnd('#').trimEnd())
            }
            ITEM.matches(line) -> {
                endParagraph()
                val m = ITEM.find(line)!!
                val box = m.groups[3]?.value
                val depth = m.groupValues[1].replace("\t", "    ").length / 2
                blocks += MdBlock.Item(depth, m.groupValues[2], box?.let { it != " " }, if (box != null) tasks++ else -1, m.groupValues[4])
            }
            QUOTE.matches(line) -> {
                endParagraph()
                val quoted = mutableListOf<String>()
                while (i < lines.size && QUOTE.matches(lines[i])) quoted += QUOTE.find(lines[i++])!!.groupValues[1]
                blocks += MdBlock.Quote(quoted.joinToString("\n"))
                continue
            }
            // A line under a list item belongs to it.
            paragraph.isEmpty() && blocks.lastOrNull() is MdBlock.Item && line.startsWith(" ") -> {
                val last = blocks.removeAt(blocks.size - 1) as MdBlock.Item
                blocks += last.copy(text = last.text + "\n" + line.trim())
            }
            else -> paragraph += line
        }
        i++
    }
    endParagraph()
    return blocks
}

// ---- Inline: **bold**, *italic*, ~~strike~~, `code`, [links](url), bare URLs ----

private val INLINE = Regex(
    """`([^`]+)`""" +                               // 1 code
        """|\*\*(.+?)\*\*|__(.+?)__""" +             // 2, 3 bold
        """|~~(.+?)~~""" +                           // 4 strike
        """|\*([^*\s][^*]*?)\*|(?<![\w])_([^_\s][^_]*?)_(?![\w])""" + // 5, 6 italic
        """|\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)""" + // 7, 8 link
        """|(https?://[^\s<>()]+[^\s<>().,;:!?'"])""",   // 9 bare URL
)
private val ESCAPED = Regex("""\\([\\`*_{}\[\]()#+\-.!~>])""")

/** Only web and mail links open, nothing else (no intents, no files). */
private fun safeUrl(url: String) = url.takeIf { Regex("^(https?|mailto):", RegexOption.IGNORE_CASE).containsMatchIn(it) }

fun inlineMarkdown(text: String, linkColor: Color, codeBackground: Color): AnnotatedString = buildAnnotatedString {
    fun plain(s: String) = append(s.replace(ESCAPED, "$1"))
    fun add(s: String, depth: Int = 0) {
        if (depth >= 8) {
            plain(s)
            return
        }
        var at = 0
        for (m in INLINE.findAll(s)) {
            plain(s.substring(at, m.range.first))
            val g = m.groups
            when {
                g[1] != null -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)) { append(g[1]!!.value) }
                g[2] != null || g[3] != null -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { add((g[2] ?: g[3])!!.value, depth + 1) }
                g[4] != null -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { add(g[4]!!.value, depth + 1) }
                g[5] != null || g[6] != null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { add((g[5] ?: g[6])!!.value, depth + 1) }
                g[7] != null -> {
                    val url = safeUrl(g[8]!!.value)
                    if (url == null) add(g[7]!!.value, depth + 1)
                    else withLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) { add(g[7]!!.value, depth + 1) }
                }
                else -> withLink(LinkAnnotation.Url(m.value, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) { append(m.value) }
            }
            at = m.range.last + 1
        }
        plain(s.substring(at))
    }
    add(text)
}

/** The note rendered; ticking a checkbox calls [onToggle] with its index (null: read only). */
@Composable
fun MarkdownView(text: String, onToggle: ((Int) -> Unit)?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    fun inline(s: String) = inlineMarkdown(s, colors.primary, colors.surfaceVariant)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in parseMarkdown(text)) when (block) {
            is MdBlock.Heading -> Text(
                inline(block.text),
                style = when (block.level) { 1 -> type.headlineSmall; 2 -> type.titleLarge; 3 -> type.titleMedium; else -> type.titleSmall },
                fontWeight = FontWeight.Bold,
            )
            is MdBlock.Paragraph -> Text(inline(block.text), style = type.bodyLarge)
            is MdBlock.Item -> if (block.task != null) {
                // The box and its text are one item, ticked by tapping either.
                Row(
                    Modifier.padding(start = (block.depth * 20).dp).let { m ->
                        if (onToggle == null) m else m.toggleable(block.task, role = Role.Checkbox) { onToggle(block.index) }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(block.task, null, Modifier.padding(end = 8.dp).size(32.dp), enabled = onToggle != null)
                    Text(
                        inline(block.text), style = type.bodyLarge,
                        textDecoration = if (block.task) TextDecoration.LineThrough else null,
                        color = if (block.task) colors.onSurfaceVariant else Color.Unspecified,
                    )
                }
            } else {
                Row(Modifier.padding(start = (block.depth * 20).dp), verticalAlignment = Alignment.Top) {
                    val bullet = if (block.marker[0].isDigit()) block.marker else "•"
                    Text(bullet, Modifier.widthIn(min = 20.dp).padding(end = 6.dp), style = type.bodyLarge)
                    Text(inline(block.text), style = type.bodyLarge)
                }
            }
            is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(colors.outlineVariant))
                Text(inline(block.text), Modifier.padding(start = 12.dp), style = type.bodyLarge, color = colors.onSurfaceVariant)
            }
            is MdBlock.Code -> Text(
                block.text,
                Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(6.dp)).horizontalScroll(rememberScrollState()).padding(12.dp),
                fontFamily = FontFamily.Monospace, style = type.bodyMedium, softWrap = false,
            )
            MdBlock.Rule -> HorizontalDivider()
        }
    }
}

// ---- Editing helpers (the website's editor.js), on the text field's value ----

/** **bold**, *italic*, `code`, [link](url): wrap the selection (or a placeholder), which ends up selected. */
fun TextFieldValue.wrap(before: String, after: String, placeholder: String): TextFieldValue {
    val start = selection.min
    val end = selection.max
    val selected = text.substring(start, end).ifEmpty { placeholder }
    val newText = text.substring(0, start) + before + selected + after + text.substring(end)
    return TextFieldValue(newText, TextRange(start + before.length, start + before.length + selected.length))
}

/** Add (or remove, if every line has it) a prefix such as "## ", "- ", "> " on each selected line. */
fun TextFieldValue.toggleLinePrefix(prefix: String): TextFieldValue {
    val start = text.lastIndexOf('\n', selection.min - 1).let { if (it == -1) 0 else it + 1 }
    var end = text.indexOf('\n', selection.max - if (selection.max > selection.min) 1 else 0)
    if (end == -1) end = text.length
    val lines = text.substring(start, end).split("\n")
    val all = lines.all { it.startsWith(prefix) }
    val changed = lines.joinToString("\n") { if (all) it.removePrefix(prefix) else prefix + it }
    val newText = text.substring(0, start) + changed + text.substring(end)
    return if (selection.collapsed) {
        val cursor = (selection.start + changed.length - (end - start)).coerceIn(start, start + changed.length)
        TextFieldValue(newText, TextRange(cursor))
    } else TextFieldValue(newText, TextRange(start, start + changed.length))
}

private val LIST_START = Regex("""^(\s*)([-*+]|(\d+)([.)]))\s+(\[[ xX]\]\s+)?""")

/**
 * A new line typed in a list continues it ("- ", "1. ", "- [ ] "); a new line
 * on an empty item ends the list instead. [old] is the value before the key:
 * returns the value to show, or null if [new] isn't that kind of new line.
 */
fun continueList(old: TextFieldValue, new: TextFieldValue): TextFieldValue? {
    val pos = old.selection.start
    if (!old.selection.collapsed || !new.selection.collapsed || new.selection.start != pos + 1) return null
    if (new.text != old.text.substring(0, pos) + "\n" + old.text.substring(pos)) return null
    val lineStart = old.text.lastIndexOf('\n', pos - 1) + 1
    val line = old.text.substring(lineStart, pos)
    val m = LIST_START.find(line) ?: return null
    if (line.length == m.value.length) {
        // Empty item: remove the marker instead of adding another one.
        return TextFieldValue(old.text.substring(0, lineStart) + old.text.substring(pos), TextRange(lineStart))
    }
    val number = m.groups[3]?.value
    val marker = number?.toLongOrNull()?.let { "${it + 1}${m.groupValues[4]}" } ?: m.groupValues[2]
    val insert = "\n${m.groupValues[1]}$marker ${if (m.groups[5] != null) "[ ] " else ""}"
    return TextFieldValue(old.text.substring(0, pos) + insert + old.text.substring(pos), TextRange(pos + insert.length))
}
