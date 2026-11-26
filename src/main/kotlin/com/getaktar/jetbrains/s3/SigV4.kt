package com.getaktar.jetbrains.s3

import com.getaktar.jetbrains.core.Hex
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.UriEncoding
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * AWS Signature Version 4, written against the spec rather than pulled in
 * from the AWS SDK, the same as in the other Aktar apps: every
 * S3-compatible provider Aktar supports speaks plain SigV4.
 */
object SigV4 {
    const val UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD"
    const val EMPTY_PAYLOAD_HASH = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    fun sha256Hex(data: String): String = sha256Hex(data.toByteArray(Charsets.UTF_8))

    fun sha256Hex(data: ByteArray): String = Hex.encode(MessageDigest.getInstance("SHA-256").digest(data))

    /** The Content-MD5 header value (base64 of the body's MD5). */
    fun contentMD5(body: String): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(body.toByteArray(Charsets.UTF_8)))

    /** Strict RFC 3986 encoding, which is what SigV4 canonicalization expects. */
    fun encodeRfc3986(value: String): String = UriEncoding.percentEncode(value) { c ->
        (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '-' || c == '_' || c == '.' || c == '~'
    }

    /** Encodes an object key for a URL path, keeping the "/" separators. */
    fun encodeKeyPath(key: String): String = key.split('/').joinToString("/") { encodeRfc3986(it) }

    fun hmac(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    private fun amzDate(date: Instant): Pair<String, String> {
        val stamp = STAMP.format(date)
        return stamp to stamp.substring(0, 8)
    }

    private fun canonicalQuery(query: List<Pair<String, String>>): String = query
        .map { (k, v) -> encodeRfc3986(k) to encodeRfc3986(v) }
        .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
        .joinToString("&") { (k, v) -> "$k=$v" }

    private fun signingKey(secret: String, day: String, region: String, service: String): ByteArray {
        val kDate = hmac("AWS4$secret".toByteArray(Charsets.UTF_8), day)
        val kRegion = hmac(kDate, region)
        val kService = hmac(kRegion, service)
        return hmac(kService, "aws4_request")
    }

    private val WHITESPACE = Regex("(?U)\\s+")

    private fun normalizeHeaderValue(value: String) = value.trim().replace(WHITESPACE, " ")

    data class SignableRequest(
        val method: String,
        val host: String,
        /** Already percent-encoded path, starting with "/". */
        val path: String,
        val query: List<Pair<String, String>>,
        val headers: Map<String, String>,
        val payloadHash: String,
    )

    /**
     * Returns the headers to send (the originals plus x-amz-date,
     * x-amz-content-sha256, the session token and Authorization). Only `host`,
     * `x-amz-*`, Content-Disposition and If-None-Match headers are signed:
     * HTTP stacks are free to adjust Content-Type, which would break a
     * signature that covered it.
     */
    fun signRequest(
        request: SignableRequest,
        credentials: StorageCredentials,
        region: String,
        date: Instant = Instant.now(),
        service: String = "s3",
    ): LinkedHashMap<String, String> {
        val (stamp, day) = amzDate(date)
        val headers = LinkedHashMap(request.headers)
        headers["x-amz-date"] = stamp
        headers["x-amz-content-sha256"] = request.payloadHash
        if (!credentials.sessionToken.isNullOrEmpty()) headers["x-amz-security-token"] = credentials.sessionToken

        val signed = LinkedHashMap<String, String>()
        signed["host"] = request.host
        for ((name, value) in headers) {
            val lower = name.lowercase()
            // Content-Disposition and If-None-Match are signed too, so they can't be stripped on the way to the bucket.
            if (lower.startsWith("x-amz-") || lower == "content-disposition" || lower == "if-none-match") signed[lower] = normalizeHeaderValue(value)
        }
        val names = signed.keys.sorted()
        val canonicalHeaders = names.joinToString("") { "$it:${signed[it]}\n" }
        val signedHeaders = names.joinToString(";")

        val canonicalRequest = listOf(
            request.method,
            request.path,
            canonicalQuery(request.query),
            canonicalHeaders,
            signedHeaders,
            request.payloadHash,
        ).joinToString("\n")

        val scope = "$day/$region/$service/aws4_request"
        val stringToSign = listOf("AWS4-HMAC-SHA256", stamp, scope, sha256Hex(canonicalRequest)).joinToString("\n")
        val signature = Hex.encode(hmac(signingKey(credentials.secretAccessKey, day, region, service), stringToSign))

        headers["Authorization"] =
            "AWS4-HMAC-SHA256 Credential=${credentials.accessKeyId}/$scope, SignedHeaders=$signedHeaders, Signature=$signature"
        return headers
    }

    data class PresignTarget(val method: String, val scheme: String, val host: String, val path: String)

    /**
     * A query-string signed (presigned) URL, valid for `expiresIn` seconds.
     * `signedHeaders` are signed along with `host` (lowercase names), so the
     * request has to send exactly those.
     */
    fun presignUrl(
        request: PresignTarget,
        credentials: StorageCredentials,
        region: String,
        expiresIn: Long,
        date: Instant = Instant.now(),
        service: String = "s3",
        signedHeaders: Map<String, String> = emptyMap(),
    ): String {
        val (stamp, day) = amzDate(date)
        val scope = "$day/$region/$service/aws4_request"
        val headers = LinkedHashMap<String, String>()
        headers["host"] = request.host
        for ((name, value) in signedHeaders) headers[name.lowercase()] = normalizeHeaderValue(value)
        val names = headers.keys.sorted()
        val query = mutableListOf(
            "X-Amz-Algorithm" to "AWS4-HMAC-SHA256",
            "X-Amz-Credential" to "${credentials.accessKeyId}/$scope",
            "X-Amz-Date" to stamp,
            "X-Amz-Expires" to expiresIn.toString(),
            "X-Amz-SignedHeaders" to names.joinToString(";"),
        )
        if (!credentials.sessionToken.isNullOrEmpty()) query.add("X-Amz-Security-Token" to credentials.sessionToken)

        val canonicalRequest = listOf(
            request.method,
            request.path,
            canonicalQuery(query),
            names.joinToString("") { "$it:${headers[it]}\n" },
            names.joinToString(";"),
            UNSIGNED_PAYLOAD,
        ).joinToString("\n")
        val stringToSign = listOf("AWS4-HMAC-SHA256", stamp, scope, sha256Hex(canonicalRequest)).joinToString("\n")
        val signature = Hex.encode(hmac(signingKey(credentials.secretAccessKey, day, region, service), stringToSign))

        return "${request.scheme}://${request.host}${request.path}?${canonicalQuery(query)}&X-Amz-Signature=$signature"
    }
}
