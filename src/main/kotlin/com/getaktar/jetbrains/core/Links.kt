package com.getaktar.jetbrains.core

import java.time.LocalDateTime

/** How a link is written into a document of a given language. */
enum class LinkStyle { MARKDOWN, HTML, PLAIN }

object Links {
    private val MARKDOWN_LANGUAGES = setOf("markdown", "mdx", "quarto", "rmd")
    private val HTML_LANGUAGES = setOf("html", "vue", "svelte", "astro", "php", "erb", "handlebars", "razor")

    /** File extensions for the same languages, for editors whose language isn't known by that ID. */
    private val MARKDOWN_EXTENSIONS = setOf("md", "markdown", "mdx", "qmd", "rmd", "mdown", "mkd")
    private val HTML_EXTENSIONS = setOf("html", "htm", "xhtml", "vue", "svelte", "astro", "php", "erb", "hbs", "handlebars", "cshtml", "razor")

    /** By language ID, the same table as the VS Code extension's. */
    fun linkStyleFor(languageId: String): LinkStyle = when {
        languageId in MARKDOWN_LANGUAGES -> LinkStyle.MARKDOWN
        languageId in HTML_LANGUAGES -> LinkStyle.HTML
        else -> LinkStyle.PLAIN
    }

    /**
     * For a file in the IDE: its language (JetBrains IDs such as "Markdown"
     * or "HTML", compared lowercased) first, then its extension.
     */
    fun linkStyleForFile(filename: String, languageId: String?): LinkStyle {
        val byLanguage = languageId?.let { linkStyleFor(it.lowercase()) } ?: LinkStyle.PLAIN
        if (byLanguage != LinkStyle.PLAIN) return byLanguage
        val ext = ContentType.pathExtension(filename).lowercase()
        return when (ext) {
            in MARKDOWN_EXTENSIONS -> LinkStyle.MARKDOWN
            in HTML_EXTENSIONS -> LinkStyle.HTML
            else -> LinkStyle.PLAIN
        }
    }

    private val LINE_BREAKS = Regex("[\\r\\n]+")
    private val MARKDOWN_SPECIAL = Regex("([\\\\\\[\\]])")
    private val NEEDS_ANGLE_BRACKETS = Regex("(?U)[\\s()<>]")

    /** Text for a Markdown link or image label: brackets and backslashes escaped, one line. */
    fun markdownLabel(text: String): String = text.replace(LINE_BREAKS, " ").replace(MARKDOWN_SPECIAL, "\\\\$1").trim()

    /** A URL as a Markdown link target: wrapped in <> when it has spaces or parentheses. */
    fun markdownTarget(url: String): String =
        if (NEEDS_ANGLE_BRACKETS.containsMatchIn(url)) "<" + url.replace("<", "%3C").replace(">", "%3E") + ">" else url

    /** Text as HTML text, so a title like `<b>` can't add markup. */
    fun escapeHTML(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

    /**
     * The link for an uploaded file: images are embedded (`![name](url)` or
     * `<img>`), anything else is a link named after the file, and in other
     * languages it's just the URL.
     */
    fun formatLink(style: LinkStyle, url: String, filename: String): String {
        val image = ContentType.isImageFilename(filename)
        return when (style) {
            LinkStyle.MARKDOWN -> {
                val label = markdownLabel(if (image) ContentType.deletingPathExtension(filename) else filename)
                "${if (image) "!" else ""}[$label](${markdownTarget(url)})"
            }
            LinkStyle.HTML ->
                if (image) "<img src=\"${escapeHTML(url)}\" alt=\"${escapeHTML(ContentType.deletingPathExtension(filename))}\">"
                else "<a href=\"${escapeHTML(url)}\">${escapeHTML(filename)}</a>"
            LinkStyle.PLAIN -> url
        }
    }

    /** Several links: one per line, or side by side for bare URLs in code. */
    fun joinLinks(style: LinkStyle, links: List<String>): String = links.joinToString(if (style == LinkStyle.PLAIN) " " else "\n")

    private val GENERIC_NAME = Regex("^(image|blob|clipboard)?(\\.[a-z0-9]+)?\\z", RegexOption.IGNORE_CASE)
    private val EXTENSION = Regex("\\.[a-z0-9]+\\z", RegexOption.IGNORE_CASE)

    /**
     * The name a pasted image gets when the clipboard has no file name (a
     * screenshot): "image.png" becomes "Pasted image 2026-11-26 143012.png".
     */
    fun pastedName(name: String, date: LocalDateTime = LocalDateTime.now()): String {
        if (!GENERIC_NAME.matches(name)) return name
        val extension = EXTENSION.find(name)?.value ?: ".png"
        fun pad(n: Int) = n.toString().padStart(2, '0')
        val stamp = "${date.year}-${pad(date.monthValue)}-${pad(date.dayOfMonth)} ${pad(date.hour)}${pad(date.minute)}${pad(date.second)}"
        return "Pasted image $stamp${extension.lowercase()}"
    }

    private val PATH_SEPARATORS = Regex("[\\\\/]")
    private val TEXT_EXTENSION = Regex("\\.(txt|md)\\z", RegexOption.IGNORE_CASE)

    /** The name a shared selection goes up as: "main.ts" becomes "main.ts.txt", so it opens as text in a browser. */
    fun snippetName(documentName: String): String {
        val base = documentName.split(PATH_SEPARATORS).last().ifEmpty { "snippet" }
        return if (TEXT_EXTENSION.containsMatchIn(base)) base else "$base.txt"
    }
}
