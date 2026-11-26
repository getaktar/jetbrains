package com.getaktar.jetbrains.core

/**
 * Extension -> MIME type table, the same as the other Aktar apps'. Covers
 * what people actually upload; anything else is application/octet-stream.
 */
object ContentType {
    private val MIME_TYPES: Map<String, String> = linkedMapOf(
        // Images
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        "bmp" to "image/bmp",
        "tif" to "image/tiff",
        "tiff" to "image/tiff",
        "svg" to "image/svg+xml",
        "svgz" to "image/svg+xml",
        "ico" to "image/x-icon",
        // Documents
        "pdf" to "application/pdf",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "key" to "application/vnd.apple.keynote",
        "pages" to "application/vnd.apple.pages",
        "numbers" to "application/vnd.apple.numbers",
        "rtf" to "text/rtf",
        "epub" to "application/epub+zip",
        // Text & code
        "txt" to "text/plain",
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "csv" to "text/csv",
        "tsv" to "text/tab-separated-values",
        "log" to "text/plain",
        "html" to "text/html",
        "htm" to "text/html",
        "xhtml" to "application/xhtml+xml",
        "xht" to "application/xhtml+xml",
        "css" to "text/css",
        "xml" to "application/xml",
        "json" to "application/json",
        "yml" to "application/yaml",
        "yaml" to "application/yaml",
        "js" to "text/javascript",
        "mjs" to "text/javascript",
        "ts" to "video/mp2t",
        "tsx" to "text/plain",
        "jsx" to "text/plain",
        "swift" to "text/x-swift",
        "py" to "text/x-python",
        "rb" to "text/x-ruby",
        "go" to "text/plain",
        "rs" to "text/plain",
        "java" to "text/x-java-source",
        "kt" to "text/plain",
        "c" to "text/x-c",
        "h" to "text/x-c",
        "cpp" to "text/x-c++src",
        "sh" to "application/x-sh",
        "sql" to "application/sql",
        // Archives
        "zip" to "application/zip",
        "gz" to "application/gzip",
        "tgz" to "application/gzip",
        "tar" to "application/x-tar",
        "bz2" to "application/x-bzip2",
        "xz" to "application/x-xz",
        "7z" to "application/x-7z-compressed",
        "rar" to "application/vnd.rar",
        "dmg" to "application/x-apple-diskimage",
        "apk" to "application/vnd.android.package-archive",
        "ipa" to "application/octet-stream",
        // Video
        "mp4" to "video/mp4",
        "m4v" to "video/x-m4v",
        "mov" to "video/quicktime",
        "webm" to "video/webm",
        "mkv" to "video/x-matroska",
        "avi" to "video/x-msvideo",
        "3gp" to "video/3gpp",
        // Audio
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "aiff" to "audio/aiff",
        // Fonts
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        // Other
        "wasm" to "application/wasm",
        "ics" to "text/calendar",
        "vcf" to "text/vcard",
    )

    /**
     * Files a browser would run as a page (HTML, SVG, XML, JavaScript): served
     * inline from the bucket's domain, a shared link to one could run scripts
     * there. They're uploaded with `Content-Disposition: attachment` so opening
     * the link downloads them; the Content-Type stays, so `<img src="x.svg">`
     * still renders.
     */
    private val ACTIVE_EXTENSIONS = setOf("html", "htm", "xhtml", "xht", "svg", "svgz", "xml", "js", "mjs")
    private val ACTIVE_CONTENT_TYPES = setOf(
        "text/html",
        "application/xhtml+xml",
        "image/svg+xml",
        "text/xml",
        "application/xml",
        "text/javascript",
        "application/javascript",
    )
    private val ARCHIVE_EXTENSIONS = setOf("zip", "gz", "tgz", "tar", "bz2", "xz", "7z", "rar")

    /**
     * Text that goes up with `; charset=utf-8` when its bytes are valid UTF-8,
     * so a browser shows "ğüşiöç" right instead of guessing another encoding.
     * Bigger files aren't checked.
     */
    private val CHARSET_TYPES = setOf("text/plain", "text/markdown", "text/csv")
    const val MAX_CHARSET_CHECK_BYTES = 16 * 1024 * 1024
    private val CHARSET_PARAMETER = Regex(";\\s*charset=", RegexOption.IGNORE_CASE)

    fun isActiveContent(keyOrFilename: String, contentType: String): Boolean {
        val type = contentType.split(';')[0].trim().lowercase()
        return pathExtension(keyOrFilename).lowercase() in ACTIVE_EXTENSIONS || type in ACTIVE_CONTENT_TYPES
    }

    /** The extra upload header for [isActiveContent] files, none for anything else. */
    fun attachmentHeaders(keyOrFilename: String, contentType: String): Map<String, String> =
        if (isActiveContent(keyOrFilename, contentType)) mapOf("Content-Disposition" to "attachment") else emptyMap()

    fun pathExtension(filename: String): String {
        val base = filename.split('/').last()
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.length - 1) return ""
        return base.substring(dot + 1)
    }

    fun deletingPathExtension(filename: String): String {
        val ext = pathExtension(filename)
        return if (ext.isNotEmpty()) filename.substring(0, filename.length - (ext.length + 1)) else filename
    }

    fun mimeTypeForExtension(ext: String): String? = MIME_TYPES[ext.lowercase()]

    /** A conventional extension for a MIME type, for files that arrive without a name. */
    fun extensionForMimeType(mimeType: String?): String? {
        if (mimeType.isNullOrEmpty()) return null
        val preferred = mapOf("image/jpeg" to "jpg", "text/plain" to "txt", "video/mp4" to "mp4", "audio/mpeg" to "mp3")
        preferred[mimeType]?.let { return it }
        return MIME_TYPES.entries.firstOrNull { it.value == mimeType }?.key
    }

    /** Extension first (like the Mac app), then the caller's own guess. */
    fun resolveContentType(filename: String, fallback: String? = null): String =
        mimeTypeForExtension(pathExtension(filename)) ?: (if (fallback.isNullOrEmpty()) "application/octet-stream" else fallback)

    fun wantsCharset(contentType: String): Boolean =
        contentType.split(';')[0].trim().lowercase() in CHARSET_TYPES && !CHARSET_PARAMETER.containsMatchIn(contentType)

    fun withUTF8Charset(contentType: String): String = "$contentType; charset=utf-8"

    /** The type without parameters such as charset. */
    fun bareContentType(contentType: String): String = contentType.split(';')[0].trim()

    /** Whether `bytes` are well-formed UTF-8 (no overlongs, surrogates or code points past U+10FFFF). */
    fun isValidUTF8(bytes: ByteArray): Boolean {
        var i = 0
        val n = bytes.size
        while (i < n) {
            val byte = bytes[i].toInt() and 0xff
            if (byte < 0x80) {
                i++
                continue
            }
            val need: Int
            val min: Int
            var code: Int
            when (byte) {
                in 0xc2..0xdf -> {
                    need = 1; min = 0x80; code = byte and 0x1f
                }
                in 0xe0..0xef -> {
                    need = 2; min = 0x800; code = byte and 0x0f
                }
                in 0xf0..0xf4 -> {
                    need = 3; min = 0x10000; code = byte and 0x07
                }
                else -> return false
            }
            for (k in 1..need) {
                if (i + k >= n) return false
                val next = bytes[i + k].toInt() and 0xff
                if ((next and 0xc0) != 0x80) return false
                code = (code shl 6) or (next and 0x3f)
            }
            if (code < min || code > 0x10ffff || (code in 0xd800..0xdfff)) return false
            i += need + 1
        }
        return true
    }

    fun isImageFilename(filename: String): Boolean = mimeTypeForExtension(pathExtension(filename))?.startsWith("image/") ?: false

    enum class FileKind { IMAGE, PDF, ARCHIVE, MOVIE, AUDIO, TEXT, GENERIC }

    fun fileKind(filename: String): FileKind {
        val ext = pathExtension(filename).lowercase()
        if (ext.isEmpty()) return FileKind.GENERIC
        if (ext in ARCHIVE_EXTENSIONS) return FileKind.ARCHIVE
        val mime = mimeTypeForExtension(ext) ?: return FileKind.GENERIC
        return when {
            mime.startsWith("image/") -> FileKind.IMAGE
            mime == "application/pdf" -> FileKind.PDF
            mime.startsWith("video/") && ext != "ts" -> FileKind.MOVIE
            mime.startsWith("audio/") -> FileKind.AUDIO
            mime.startsWith("text/") || ext in setOf("json", "xml", "yml", "yaml", "sh", "sql") -> FileKind.TEXT
            else -> FileKind.GENERIC
        }
    }
}
