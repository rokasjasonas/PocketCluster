package com.rokapps.pocketcluster.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokapps.pocketcluster.core.Markdown

private val CodeBg = Color(0xFF070914)
private val CodeFg = Color(0xFFC3E88D)
private val InlineCodeBg = Color(0x33FFFFFF)

/** Renders Markdown produced by the model. Text is selectable (long-press to copy). */
@Composable
fun MarkdownText(src: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified) {
    val blocks = remember(src) { Markdown.parse(src) }
    val link = MaterialTheme.colorScheme.secondary
    SelectionContainer(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (b in blocks) when (b) {
                is Markdown.Block.Heading -> Text(
                    inlineText(b.text, link),
                    style = when (b.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium
                        else -> MaterialTheme.typography.titleSmall
                    },
                    fontWeight = FontWeight.SemiBold, color = color,
                )
                is Markdown.Block.Paragraph -> Text(inlineText(b.text, link), color = color)
                is Markdown.Block.Item -> Row(Modifier.padding(start = (b.depth * 14).dp)) {
                    Text(b.ordinal ?: "•", Modifier.widthIn(min = 18.dp), color = MaterialTheme.colorScheme.primary)
                    Text(inlineText(b.text, link), color = color)
                }
                is Markdown.Block.Quote -> Row {
                    Box(Modifier.width(3.dp).height(20.dp).background(MaterialTheme.colorScheme.primary))
                    Text(inlineText(b.text, link), Modifier.padding(start = 8.dp), fontStyle = FontStyle.Italic, color = Color(0xFFB0B8DA))
                }
                is Markdown.Block.Code -> Column(
                    Modifier.fillMaxWidth().background(CodeBg, RoundedCornerShape(8.dp)).padding(10.dp),
                ) {
                    if (b.lang.isNotEmpty()) Muted(b.lang)
                    Box(Modifier.horizontalScroll(rememberScrollState())) {
                        Text(b.text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = CodeFg, softWrap = false)
                    }
                }
                Markdown.Block.Rule -> Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF3A4170)))
                is Markdown.Block.Table -> Box(Modifier.horizontalScroll(rememberScrollState())) {
                    Column(Modifier.background(CodeBg.copy(alpha = 0.5f), RoundedCornerShape(8.dp)).padding(8.dp)) {
                        b.rows.forEachIndexed { r, row ->
                            Row {
                                row.forEach { cell ->
                                    Text(
                                        inlineText(cell, link), Modifier.width(120.dp).padding(4.dp),
                                        fontWeight = if (r == 0) FontWeight.SemiBold else null, fontSize = 13.sp, color = color,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

fun inlineText(src: String, linkColor: Color): AnnotatedString = buildAnnotatedString {
    for (s in Markdown.inline(src)) {
        val style = SpanStyle(
            fontWeight = if (Markdown.Style.Bold in s.styles) FontWeight.Bold else null,
            fontStyle = if (Markdown.Style.Italic in s.styles) FontStyle.Italic else null,
            fontFamily = if (Markdown.Style.Code in s.styles) FontFamily.Monospace else null,
            background = if (Markdown.Style.Code in s.styles) InlineCodeBg else Color.Unspecified,
            textDecoration = if (Markdown.Style.Strike in s.styles) TextDecoration.LineThrough else null,
        )
        if (s.url != null) {
            withLink(LinkAnnotation.Url(s.url, TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)))) {
                withStyle(style) { append(s.text) }
            }
        } else withStyle(style) { append(s.text) }
    }
}
