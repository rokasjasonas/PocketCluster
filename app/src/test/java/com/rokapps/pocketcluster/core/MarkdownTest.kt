package com.rokapps.pocketcluster.core

import com.rokapps.pocketcluster.core.Markdown.Block
import com.rokapps.pocketcluster.core.Markdown.Span
import com.rokapps.pocketcluster.core.Markdown.Style
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    @Test fun blocks() {
        val md = """
            # Title
            Some **bold** text
            continues here.

            - one
            - two
              1. nested
            > quoted
            ---
            ```kotlin
            fun x() = 1
            ```
        """.trimIndent()
        assertEquals(
            listOf(
                Block.Heading(1, "Title"),
                Block.Paragraph("Some **bold** text\ncontinues here."),
                Block.Item(null, 0, "one"),
                Block.Item(null, 0, "two"),
                Block.Item("1.", 1, "nested"),
                Block.Quote("quoted"),
                Block.Rule,
                Block.Code("kotlin", "fun x() = 1"),
            ),
            Markdown.parse(md),
        )
    }

    @Test fun unclosedFenceWhileStreaming() {
        assertEquals(
            listOf(Block.Paragraph("Here:"), Block.Code("", "line 1\nline 2")),
            Markdown.parse("Here:\n```\nline 1\nline 2"),
        )
    }

    @Test fun table() {
        assertEquals(
            listOf(Block.Table(listOf(listOf("a", "b"), listOf("1", "2")))),
            Markdown.parse("| a | b |\n|---|---|\n| 1 | 2 |"),
        )
    }

    @Test fun inlineStyles() {
        assertEquals(
            listOf(
                Span("a "), Span("bold", setOf(Style.Bold)), Span(" "), Span("it", setOf(Style.Italic)),
                Span(" "), Span("x()", setOf(Style.Code)), Span(" "),
                Span("link", setOf(Style.Link), "https://e.com"),
            ),
            Markdown.inline("a **bold** *it* `x()` [link](https://e.com)"),
        )
    }

    @Test fun literalMarkersStayText() {
        assertEquals(listOf(Span("2 * 3 = 6 and snake_case_name")), Markdown.inline("2 * 3 = 6 and snake_case_name"))
        assertEquals(listOf(Span("**unclosed")), Markdown.inline("**unclosed"))
    }
}
