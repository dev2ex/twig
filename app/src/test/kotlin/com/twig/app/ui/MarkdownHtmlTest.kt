package com.twig.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownHtmlTest {
    @Test fun arabicTableUsesRtlColumnOrderAndScrollDirection() {
        val html = MarkdownHtml.render("| 123 | أهلا | English |\n| --- | --- | --- |")

        assertTrue(html.contains("<div class=\"table-scroll\" dir=\"rtl\"><table>"))
        assertTrue(html.contains("<th dir=\"auto\">123</th><th dir=\"auto\">أهلا</th><th dir=\"auto\">English</th>"))
    }

    @Test fun englishFirstMixedTableUsesLtrColumnOrder() {
        val html = MarkdownHtml.render("| English | أهلا |\n| --- | --- |")

        assertTrue(html.contains("<div class=\"table-scroll\" dir=\"ltr\"><table>"))
    }

    @Test fun quoteUsesFirstParagraphForItsDirection() {
        val html = MarkdownHtml.render(">\n> **أهلا**\n>\n> English")

        assertTrue(html.contains("<blockquote dir=\"auto\"><p><strong>أهلا</strong></p>"))
        assertTrue(html.contains("<p dir=\"auto\">English</p>"))
    }
}
