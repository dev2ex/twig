package com.twig.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownHtmlTest {
    @Test fun rendersHtmlBlocksAndInlineTags() {
        val html = MarkdownHtml.render(
            "<p align=\"center\">\n<img src=\"docs/logo.png\" width=\"120\" alt=\"Logo\">\n</p>\n\n" +
                "Hello <sub>world</sub>",
        )

        assertTrue(html.contains("<p align=\"center\">\n<img src=\"docs/logo.png\" width=\"120\" alt=\"Logo\">\n</p>"))
        assertTrue(html.contains("<p dir=\"auto\">Hello <sub>world</sub></p>"))
    }

    @Test fun keepsCodeAndUnsupportedMarkupAsTextAndDropsActiveAttributes() {
        val html = MarkdownHtml.render("`<b>` \\<b> <iframe src=x> <img src=x onerror='run()'> 1 < 2")

        assertTrue(html.contains("<code dir=\"ltr\">&lt;b&gt;</code> &lt;b&gt; &lt;iframe src=x&gt; <img src=\"x\"> 1 &lt; 2"))
        assertFalse(html.contains("onerror"))
    }

    @Test fun codeBlockUsesFirstStrongCharacterForScrollDirection() {
        val html = MarkdownHtml.render("~~~text\n123 ...\nأهلا\nEnglish\n~~~")

        assertTrue(html.contains("<pre dir=\"rtl\"><code class=\"language-text\">"))
        assertTrue(html.contains("<span dir=\"auto\">أهلا</span>\n<span dir=\"auto\">English</span>"))
    }

    @Test fun englishFirstAndNeutralCodeBlocksOpenOnTheLeft() {
        for (code in listOf("English\nأهلا", "123 ...")) {
            assertTrue(MarkdownHtml.render("~~~\n$code\n~~~").contains("<pre dir=\"ltr\"><code>"))
        }
    }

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
