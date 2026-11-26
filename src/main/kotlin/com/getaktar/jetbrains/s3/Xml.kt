package com.getaktar.jetbrains.s3

/**
 * Just enough XML reading for S3 responses (ListObjectsV2 and error
 * bodies). They are flat, machine-generated documents, so tag matching is
 * reliable and saves shipping a full XML parser.
 */
object Xml {
    private val ENTITY = Regex("&(#x[0-9a-f]+|#\\d+|amp|lt|gt|quot|apos);", RegexOption.IGNORE_CASE)

    private fun decodeEntities(value: String): String = ENTITY.replace(value) { match ->
        val entity = match.groupValues[1]
        when (entity.lowercase()) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val code = if (entity[1] == 'x' || entity[1] == 'X') entity.substring(2).toLongOrNull(16) else entity.substring(1).toLongOrNull()
                if (code != null && code in 0..0x10ffff) String(Character.toChars(code.toInt())) else ""
            }
        }
    }

    /** Raw inner content of every `<tag>...</tag>` block. */
    fun blocks(xml: String, tag: String): List<String> {
        val pattern = Regex("<${Regex.escape(tag)}(?:\\s[^>]*)?>([\\s\\S]*?)</${Regex.escape(tag)}>")
        return pattern.findAll(xml).map { it.groupValues[1] }.toList()
    }

    /** Decoded text of the first `<tag>` element, if present. */
    fun value(xml: String, tag: String): String? = blocks(xml, tag).firstOrNull()?.let { decodeEntities(it) }

    fun values(xml: String, tag: String): List<String> = blocks(xml, tag).map { decodeEntities(it) }
}
