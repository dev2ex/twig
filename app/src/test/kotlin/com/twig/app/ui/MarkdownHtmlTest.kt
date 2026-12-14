package com.twig.app.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownHtmlTest {
    @Test fun tableLayoutScriptUsesTheNonceAuthorizedByThePreviewPolicy() {
        val preview = MarkdownHtml.render("| Name | Note |\n| --- | --- |\n| A | B |")
        val nonce = Regex("""<script nonce="([^"]+)">""").find(preview.html)?.groupValues?.get(1)

        assertTrue(preview.hasTableLayout)
        assertTrue(nonce != null && preview.html.contains("script-src 'nonce-$nonce'"))
        assertFalse(MarkdownHtml.render("# No table").hasTableLayout)
    }

    @Test fun rendersHtmlBlocksAndInlineTags() {
        val html = MarkdownHtml.render(
            "<p align=\"center\">\n<img src=\"docs/logo.png\" width=\"120\" alt=\"Logo\">\n</p>\n\n" +
                "Hello <sub>world</sub>",
        ).html

        assertTrue(html.contains("<p align=\"center\">\n<img src=\"docs/logo.png\" width=\"120\" alt=\"Logo\">\n</p>"))
        assertTrue(html.contains("<p dir=\"auto\">Hello <sub>world</sub></p>"))
    }

    @Test fun keepsCodeAndUnsupportedMarkupAsTextAndDropsActiveAttributes() {
        val html = MarkdownHtml.render("`<b>` \\<b> <iframe src=x> <img src=x onerror='run()'> 1 < 2").html

        assertTrue(html.contains("<code dir=\"ltr\">&lt;b&gt;</code> &lt;b&gt; &lt;iframe src=x&gt; <img src=\"x\"> 1 &lt; 2"))
        assertFalse(html.contains("onerror"))
    }

    @Test fun codeBlockUsesFirstStrongCharacterForScrollDirection() {
        val html = MarkdownHtml.render("~~~text\n123 ...\nأهلا\nEnglish\n~~~").html

        assertTrue(html.contains("<pre dir=\"rtl\"><code class=\"language-text\">"))
        assertTrue(html.contains("<span dir=\"auto\">أهلا</span>\n<span dir=\"auto\">English</span>"))
    }

    @Test fun englishFirstAndNeutralCodeBlocksOpenOnTheLeft() {
        for (code in listOf("English\nأهلا", "123 ...")) {
            assertTrue(MarkdownHtml.render("~~~\n$code\n~~~").html.contains("<pre dir=\"ltr\"><code>"))
        }
    }

    @Test fun arabicTableUsesRtlColumnOrderAndScrollDirection() {
        val html = MarkdownHtml.render("| 123 | أهلا | English |\n| --- | --- | --- |").html

        assertTrue(html.contains("<div class=\"table-scroll\" dir=\"rtl\"><table>"))
        assertTrue(html.contains("<th dir=\"auto\">123</th><th dir=\"auto\">أهلا</th><th dir=\"auto\">English</th>"))
    }

    @Test fun englishFirstMixedTableUsesLtrColumnOrder() {
        val html = MarkdownHtml.render("| English | أهلا |\n| --- | --- |").html

        assertTrue(html.contains("<div class=\"table-scroll\" dir=\"ltr\"><table>"))
    }

    @Test fun quoteUsesFirstParagraphForItsDirection() {
        val html = MarkdownHtml.render(">\n> **أهلا**\n>\n> English").html

        assertTrue(html.contains("<blockquote dir=\"auto\"><p><strong>أهلا</strong></p>"))
        assertTrue(html.contains("<p dir=\"auto\">English</p>"))
    }
}
