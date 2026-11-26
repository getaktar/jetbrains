package com.getaktar.jetbrains.s3

data class ParsedEndpoint(
    val scheme: String,
    /** Host, plus the port when it isn't the scheme's default. */
    val host: String,
    /** Any path in the endpoint URL, without a trailing slash (usually ""). */
    val basePath: String,
)

object Endpoint {
    private val URL = Regex("^([a-z][a-z0-9+.-]*)://([^/?#]+)([^?#]*)", RegexOption.IGNORE_CASE)
    private val TRAILING_SLASHES = Regex("/+\\z")

    /**
     * Parses the endpoint by hand, the same way on every platform. A bare host
     * ("s3.example.com") is treated as HTTPS, as on the Mac.
     */
    fun parse(raw: String): ParsedEndpoint? {
        var value = raw.trim()
        if (value.isEmpty()) return null
        if (!value.contains("://")) value = "https://$value"
        val match = URL.find(value) ?: return null
        val scheme = match.groupValues[1].lowercase()
        var host = match.groupValues[2].lowercase()
        if ((scheme == "https" && host.endsWith(":443")) || (scheme == "http" && host.endsWith(":80"))) {
            host = host.substring(0, host.lastIndexOf(':'))
        }
        val basePath = match.groupValues[3].replace(TRAILING_SLASHES, "")
        return ParsedEndpoint(scheme, host, basePath)
    }
}
