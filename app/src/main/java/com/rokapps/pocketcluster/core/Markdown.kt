package com.rokapps.pocketcluster.core

/**
 * A deliberately small Markdown parser for chat output: enough for what LLMs actually emit
 * (headings, lists, fenced code, quotes, rules, bold/italic/code/links), pure Kotlin so it is
 * unit-testable and renders while a reply is still streaming (an unclosed fence is just code).
 */
object Markdown {

    sealed interface Block {
        data class Heading(val level: Int, val text: String) : Block
        data class Paragraph(val text: String) : Block
        data class Code(val lang: String, val text: String) : Block
        data class Quote(val text: String) : Block
        /** One list item; [ordinal] is null for bullets. [depth] counts indent levels. */
        data class Item(val ordinal: String?, val depth: Int, val text: String) : Block
        data object Rule : Block
        data class Table(val rows: List<List<String>>) : Block
    }

    enum class Style { Bold, Italic, Code, Strike, Link }

    /** A run of text with styles; [url] is set for links. */
    data class Span(val text: String, val styles: Set<Style> = emptySet(), val url: String? = null)

    private val heading = Regex("^(#{1,6})\\s+(.*?)\\s*#*\\s*$")
    private val bullet = Regex("^(\\s*)[-*+]\\s+(.*)$")
    private val ordered = Regex("^(\\s*)(\\d{1,3})[.)]\\s+(.*)$")
    private val rule = Regex("^\\s*([-*_])(\\s*\\1){2,}\\s*$")
    private val fence = Regex("^\\s*(```|~~~)\\s*([\\w+#.-]*).*$")
    private val tableSep = Regex("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?\\s*$")

    fun parse(src: String): List<Block> {
        val out = mutableListOf<Block>()
        val lines = src.replace("\r\n", "\n").split('\n')
        val para = StringBuilder()
        fun flush() {
            if (para.isNotBlank()) out += Block.Paragraph(para.toString().trim())
            para.clear()
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val f = fence.matchEntire(line)
            if (f != null) {
                flush()
                val marker = f.groupValues[1]
                val code = StringBuilder()
                i++
                while (i < lines.size && !lines[i].trim().startsWith(marker)) {
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[i]); i++
                }
                out += Block.Code(f.groupValues[2], code.toString())
                i++ // closing fence (or past the end while streaming)
                continue
            }
            if (line.isBlank()) { flush(); i++; continue }
            heading.matchEntire(line)?.let {
                flush(); out += Block.Heading(it.groupValues[1].length, it.groupValues[2]); i++
            }?.let { continue }
            if (rule.matches(line)) { flush(); out += Block.Rule; i++; continue }
            // Table: a pipe row followed by a separator row.
            if (line.contains('|') && i + 1 < lines.size && tableSep.matches(lines[i + 1])) {
                flush()
                val rows = mutableListOf(cells(line))
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) { rows += cells(lines[i]); i++ }
                out += Block.Table(rows)
                continue
            }
            bullet.matchEntire(line)?.let {
                flush(); out += Block.Item(null, depth(it.groupValues[1]), it.groupValues[2]); i++
            }?.let { continue }
            ordered.matchEntire(line)?.let {
                flush(); out += Block.Item(it.groupValues[2] + ".", depth(it.groupValues[1]), it.groupValues[3]); i++
            }?.let { continue }
            if (line.trimStart().startsWith(">")) {
                flush()
                val q = StringBuilder()
                while (i < lines.size && lines[i].trimStart().startsWith(">")) {
                    if (q.isNotEmpty()) q.append('\n')
                    q.append(lines[i].trimStart().removePrefix(">").removePrefix(" ")); i++
                }
                out += Block.Quote(q.toString())
                continue
            }
            // Lazy continuation of a list item.
            val last = out.lastOrNull()
            if (para.isEmpty() && last is Block.Item && line.startsWith("  ")) {
                out[out.lastIndex] = last.copy(text = last.text + " " + line.trim()); i++; continue
            }
            if (para.isNotEmpty()) para.append('\n')
            para.append(line.trimEnd())
            i++
        }
        flush()
        return out
    }

    private fun depth(indent: String) = indent.replace("\t", "    ").length / 2

    private fun cells(row: String): List<String> =
        row.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    /** Inline styles: `code`, **bold**, __bold__, *italic*, _italic_, ~~strike~~, [text](url). */
    fun inline(src: String): List<Span> {
        val out = mutableListOf<Span>()
        val buf = StringBuilder()
        val styles = mutableSetOf<Style>()
        fun emit() {
            if (buf.isNotEmpty()) {
                val last = out.lastOrNull()
                if (last != null && last.styles == styles && last.url == null) out[out.lastIndex] = last.copy(text = last.text + buf)
                else out += Span(buf.toString(), styles.toSet())
                buf.clear()
            }
        }
        fun toggle(s: Style) { emit(); if (!styles.remove(s)) styles += s }
        var i = 0
        while (i < src.length) {
            val c = src[i]
            when {
                c == '\\' && i + 1 < src.length && src[i + 1] in "\\`*_~[]()#" -> { buf.append(src[i + 1]); i += 2 }
                c == '`' -> {
                    val end = src.indexOf('`', i + 1)
                    if (end < 0) { buf.append(c); i++ } else {
                        emit(); out += Span(src.substring(i + 1, end), styles + Style.Code); i = end + 1
                    }
                }
                src.startsWith("**", i) || src.startsWith("__", i) -> {
                    val m = src.substring(i, i + 2)
                    if (Style.Bold in styles || src.indexOf(m, i + 2) > i + 2) toggle(Style.Bold) else buf.append(m)
                    i += 2
                }
                src.startsWith("~~", i) -> {
                    if (Style.Strike in styles || src.indexOf("~~", i + 2) > i + 2) toggle(Style.Strike) else buf.append("~~")
                    i += 2
                }
                c == '*' || (c == '_' && (i == 0 || !src[i - 1].isLetterOrDigit())) || (c == '_' && Style.Italic in styles) -> {
                    val closes = Style.Italic in styles
                    val opens = !closes && i + 1 < src.length && !src[i + 1].isWhitespace() && src.indexOf(c, i + 1) > i + 1
                    if (closes || opens) toggle(Style.Italic) else buf.append(c)
                    i++
                }
                c == '[' -> {
                    val close = src.indexOf("](", i)
                    val end = if (close > 0) src.indexOf(')', close + 2) else -1
                    if (close > 0 && end > 0 && !src.substring(i + 1, close).contains('\n')) {
                        emit()
                        out += Span(src.substring(i + 1, close), styles + Style.Link, src.substring(close + 2, end))
                        i = end + 1
                    } else { buf.append(c); i++ }
                }
                else -> { buf.append(c); i++ }
            }
        }
        emit()
        return out
    }
}
