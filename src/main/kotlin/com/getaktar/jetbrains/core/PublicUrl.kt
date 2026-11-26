package com.getaktar.jetbrains.core

/**
 * Separated from uploading: publicURL = publicBaseURL + objectKey.
 * The S3 upload endpoint and the public serving URL are never assumed to be the same host.
 */
object PublicUrl {
    /**
     * What `encodeURIComponent` leaves alone, plus the characters
     * Foundation's `urlPathAllowed` keeps, so links match the Mac app's byte
     * for byte.
     */
    private const val PATH_UNRESERVED = "-_.!~*'()$&+,:;=@"

    private fun encodePathSegment(segment: String): String = UriEncoding.percentEncode(segment) { c ->
        (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || PATH_UNRESERVED.indexOf(c) >= 0
    }

    /**
     * Users commonly enter a bare domain (e.g. "img.example.com") without a
     * scheme. Assume HTTPS in that case, since a schemeless URL can't be loaded.
     */
    fun normalizeBaseURL(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains("://")) return trimmed
        return "https://$trimmed"
    }

    fun resolvePublicURL(baseURL: String, objectKey: String): String {
        var base = normalizeBaseURL(baseURL)
        if (base.endsWith("/")) base = base.dropLast(1)
        val encodedKey = objectKey.split('/').joinToString("/") { encodePathSegment(it) }
        return "$base/$encodedKey"
    }

    private val SCHEME = Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE)

    /** Records saved with a schemeless base URL are treated as HTTPS. */
    fun openableURL(urlString: String): String = if (SCHEME.containsMatchIn(urlString)) urlString else "https://$urlString"

    fun displayURL(urlString: String): String = urlString.replaceFirst("https://", "").replaceFirst("http://", "")

    private val HTTP_AUTHORITY = Regex("^https?://([^/?#]+)", RegexOption.IGNORE_CASE)
    private val PORT_SUFFIX = Regex(":\\d*\\z")

    /** The host of an http(s) address (a bare domain counts, as https), lowercased, without a port; null when there's none. */
    private fun httpHost(raw: String): String? {
        val authority = HTTP_AUTHORITY.find(normalizeBaseURL(raw))?.groupValues?.get(1) ?: return null
        val host = authority.substring(authority.lastIndexOf('@') + 1).lowercase()
        val bare = if (host.startsWith("[")) {
            val close = host.indexOf(']')
            if (close == -1) host.substring(1) else host.substring(1, close)
        } else {
            host.replace(PORT_SUFFIX, "")
        }
        return bare.ifEmpty { null }
    }

    private val PROVIDER_DOMAINS = listOf("r2.dev", "amazonaws.com", "backblazeb2.com", "digitaloceanspaces.com")

    /**
     * The host of `baseURL` when it's a domain of the user's own, not one the
     * provider made: the endpoint's host (or a bucket under it), r2.dev, or an
     * S3, Backblaze or DigitalOcean bucket host. Null otherwise. Same rule as
     * the Mac app.
     */
    fun ownDomainHost(baseURL: String, endpoint: String): String? {
        if (baseURL.isBlank()) return null
        val host = httpHost(baseURL) ?: return null
        val providerHosts = PROVIDER_DOMAINS.toMutableList()
        val endpointHost = if (endpoint.isNotBlank()) httpHost(endpoint) else null
        if (endpointHost != null) providerHosts.add(endpointHost)
        return if (providerHosts.any { host == it || host.endsWith(".$it") }) null else host
    }
}

/** Percent-encoding over UTF-8 bytes, the way JavaScript's `encodeURIComponent` does it. */
object UriEncoding {
    private const val HEX = "0123456789ABCDEF"

    fun percentEncode(value: String, keep: (Char) -> Boolean): String {
        val out = StringBuilder(value.length)
        val bytes = value.toByteArray(Charsets.UTF_8)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            if (v < 0x80 && keep(v.toChar())) {
                out.append(v.toChar())
            } else {
                out.append('%').append(HEX[v shr 4]).append(HEX[v and 0x0f])
            }
        }
        return out.toString()
    }

    /** `encodeURIComponent`: keeps A-Z a-z 0-9 and `-_.!~*'()`. */
    fun encodeURIComponent(value: String): String = percentEncode(value) { c ->
        (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || "-_.!~*'()".indexOf(c) >= 0
    }
}
