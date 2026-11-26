package com.getaktar.jetbrains

import com.getaktar.jetbrains.core.ContentType
import com.getaktar.jetbrains.core.LinkStyle
import com.getaktar.jetbrains.core.Links
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class LinksTest {
    @Test
    fun `link style follows the language`() {
        assertEquals(LinkStyle.MARKDOWN, Links.linkStyleFor("markdown"))
        assertEquals(LinkStyle.MARKDOWN, Links.linkStyleFor("mdx"))
        assertEquals(LinkStyle.HTML, Links.linkStyleFor("html"))
        assertEquals(LinkStyle.PLAIN, Links.linkStyleFor("typescript"))
        // JetBrains language IDs, then the extension.
        assertEquals(LinkStyle.MARKDOWN, Links.linkStyleForFile("README.md", "Markdown"))
        assertEquals(LinkStyle.HTML, Links.linkStyleForFile("index.html", "HTML"))
        assertEquals(LinkStyle.HTML, Links.linkStyleForFile("App.vue", "TEXT"))
        assertEquals(LinkStyle.MARKDOWN, Links.linkStyleForFile("notes.md", null))
        assertEquals(LinkStyle.PLAIN, Links.linkStyleForFile("main.kt", "kotlin"))
    }

    @Test
    fun `markdown links embed images and name other files`() {
        assertEquals("![Shot 1](https://f.example.com/a.png)", Links.formatLink(LinkStyle.MARKDOWN, "https://f.example.com/a.png", "Shot 1.png"))
        assertEquals("[report \\[v2\\].pdf](https://f.example.com/r.pdf)", Links.formatLink(LinkStyle.MARKDOWN, "https://f.example.com/r.pdf", "report [v2].pdf"))
        assertEquals("<https://f.example.com/a b.png>", Links.markdownTarget("https://f.example.com/a b.png"))
        assertEquals("<https://f.example.com/a(1).png>", Links.markdownTarget("https://f.example.com/a(1).png"))
        assertEquals("<https://f.example.com/%3Ca%3E b>", Links.markdownTarget("https://f.example.com/<a> b"))
        assertEquals("two lines", Links.markdownLabel("two\nlines"))
        assertEquals("a\\\\b", Links.markdownLabel("a\\b"))
    }

    @Test
    fun `html and plain links`() {
        assertEquals("<img src=\"https://f.example.com/a.png?x=1&amp;y=2\" alt=\"a&quot;b\">", Links.formatLink(LinkStyle.HTML, "https://f.example.com/a.png?x=1&y=2", "a\"b.png"))
        assertEquals("<a href=\"https://f.example.com/r.zip\">&lt;r&gt;.zip</a>", Links.formatLink(LinkStyle.HTML, "https://f.example.com/r.zip", "<r>.zip"))
        assertEquals("https://f.example.com/a.png", Links.formatLink(LinkStyle.PLAIN, "https://f.example.com/a.png", "a.png"))
        assertEquals("a\nb", Links.joinLinks(LinkStyle.MARKDOWN, listOf("a", "b")))
        assertEquals("a b", Links.joinLinks(LinkStyle.PLAIN, listOf("a", "b")))
    }

    @Test
    fun `screenshots get a dated name, named files keep theirs`() {
        val date = LocalDateTime.of(2026, 11, 26, 14, 30, 12)
        assertEquals("Pasted image 2026-11-26 143012.png", Links.pastedName("image.png", date))
        assertEquals("Pasted image 2026-11-26 143012.png", Links.pastedName("", date))
        assertEquals("Pasted image 2026-11-26 143012.jpeg", Links.pastedName("image.JPEG", date))
        assertEquals("diagram.png", Links.pastedName("diagram.png", date))
        assertEquals("image.png\n", Links.pastedName("image.png\n", date))
    }

    @Test
    fun `snippets go up as text`() {
        assertEquals("main.ts.txt", Links.snippetName("/repo/src/main.ts"))
        assertEquals("notes.md", Links.snippetName("C:\\repo\\notes.md"))
        assertEquals("log.txt", Links.snippetName("/repo/log.txt"))
        assertEquals("snippet.txt", Links.snippetName("/repo/"))
    }

    @Test
    fun `shared snippets are text that gets a UTF-8 charset`() {
        assertEquals("text/plain", ContentType.resolveContentType(Links.snippetName("/repo/main.ts")))
        assertTrue(ContentType.wantsCharset("text/plain"))
        assertTrue(ContentType.isValidUTF8("çğış".toByteArray()))
        assertFalse(ContentType.isValidUTF8(byteArrayOf(0xc3.toByte())))
    }
}
