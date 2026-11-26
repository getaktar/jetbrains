package com.getaktar.jetbrains.core

import java.security.SecureRandom
import java.time.LocalDateTime
import java.util.UUID

/** What the editor-specific variables are filled with. */
data class WorkspaceContext(
    /** The project's (or content root's) name ("" outside a project). */
    val workspace: String = "",
    /** The open document's base name, without its extension ("" when none). */
    val document: String = "",
    /** The document's folder inside the project ("" at its root). */
    val documentFolder: String = "",
)

object ObjectKey {
    /** The template used when neither the setting nor the destination gives one. */
    const val DEFAULT_KEY_TEMPLATE = "{year}/{month}/{short}.{ext}"

    private val random = SecureRandom()

    private fun pad(value: Int, length: Int = 2) = value.toString().padStart(length, '0')

    /** Without control characters (U+0000 to U+001F and U+007F). */
    fun withoutControlCharacters(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val code = text.codePointAt(i)
            if (code > 0x1f && code != 0x7f) out.appendCodePoint(code)
            i += Character.charCount(code)
        }
        return out.toString()
    }

    /**
     * A name as it may go into a generated key: no slashes, backslashes or
     * control characters, so a variable can't add folders or climb out of the
     * template's path. A name left empty, "." or ".." is "file".
     */
    fun sanitizeFilename(name: String): String {
        val cleaned = withoutControlCharacters(name.replace("/", "").replace("\\", "")).trim()
        return if (cleaned == "" || cleaned == "." || cleaned == "..") "file" else cleaned
    }

    /** A project folder as a key path: each segment cleaned, empty ones dropped. */
    private fun sanitizeFolder(folder: String): String = folder
        .split('/')
        .map { withoutControlCharacters(it).trim() }
        .filter { it != "" && it != "." && it != ".." }
        .joinToString("/")

    /**
     * Why a key or prefix can't be used, or null when it can: no leading "/",
     * no empty, "." or ".." segments and no control characters. One trailing
     * "/" (a folder) is fine.
     */
    fun invalidKeyReason(key: String): String? {
        val segments = key.removeSuffix("/").split('/')
        if (key.startsWith("/") || withoutControlCharacters(key) != key || segments.any { it == "" || it == "." || it == ".." }) {
            return "invalid"
        }
        return null
    }

    private fun randomHex(length: Int): String {
        val bytes = ByteArray((length + 1) / 2).also { random.nextBytes(it) }
        return Hex.encode(bytes).substring(0, length)
    }

    private val REPEATED_SLASHES = Regex("/{2,}")
    private val LEADING_SLASHES = Regex("^/+")
    private val DOT_BEFORE_SLASH_OR_END = Regex("\\.(?=\\z|/)")

    /**
     * The key for an upload: the template with its variables filled in. The
     * variables are the Aktar apps' ({year} {month} {day} {date} {time}
     * {filename} {uuid} {random} {short} {ext} {sha256}) plus three for the
     * editor: {workspace}, {document} and {documentFolder}.
     *
     * With `sha256` given, {short} comes from the hash rather than chance, so
     * the same file always gets the same key.
     */
    fun generateObjectKey(
        template: String,
        originalFilename: String,
        date: LocalDateTime = LocalDateTime.now(),
        workspace: WorkspaceContext? = null,
        sha256: String? = null,
        shortCode: (() -> String)? = null,
    ): String {
        val filename = sanitizeFilename(originalFilename)
        val year = pad(date.year, 4)
        val month = pad(date.monthValue)
        val day = pad(date.dayOfMonth)
        val time = "${pad(date.hour)}${pad(date.minute)}${pad(date.second)}"
        val short = when {
            !ShortKeys.usesShortCode(template) -> ""
            !sha256.isNullOrEmpty() -> ShortKeys.shortCodeFromHash(sha256)
            else -> (shortCode ?: { ShortKeys.makeShortCode() })()
        }

        val replacements = listOf(
            "{year}" to year,
            "{month}" to month,
            "{day}" to day,
            "{date}" to "$year-$month-$day",
            "{time}" to time,
            "{workspace}" to (if (!workspace?.workspace.isNullOrEmpty()) sanitizeFilename(workspace!!.workspace) else ""),
            "{documentFolder}" to sanitizeFolder(workspace?.documentFolder ?: ""),
            "{document}" to (if (!workspace?.document.isNullOrEmpty()) sanitizeFilename(workspace!!.document) else ""),
            "{filename}" to ContentType.deletingPathExtension(filename),
            "{uuid}" to UUID.randomUUID().toString().lowercase(),
            "{random}" to randomHex(8),
            "{short}" to short,
            "{ext}" to ContentType.pathExtension(filename).lowercase(),
            "{sha256}" to (sha256 ?: ""),
        )

        var result = template
        for ((token, value) in replacements) result = result.replace(token, value)
        // An empty {workspace}, {documentFolder} or {document} mustn't leave "a//b" or a leading "/".
        result = result.replace(REPEATED_SLASHES, "/").replace(LEADING_SLASHES, "")
        // A file without an extension mustn't end in "name.".
        return result.replace(DOT_BEFORE_SLASH_OR_END, "")
    }
}
