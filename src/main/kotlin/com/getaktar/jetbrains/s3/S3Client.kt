package com.getaktar.jetbrains.s3

import com.getaktar.jetbrains.core.BucketListing
import com.getaktar.jetbrains.core.BucketObject
import com.getaktar.jetbrains.core.ConnectionResult
import com.getaktar.jetbrains.core.ContentType
import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ObjectInfo
import com.getaktar.jetbrains.core.PublicLinkCheck
import com.getaktar.jetbrains.core.PublicUrl
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.StorageError
import com.getaktar.jetbrains.core.StorageErrorKind
import java.io.IOException
import java.net.http.HttpTimeoutException
import java.time.Instant
import java.util.UUID

enum class StorageKind { S3, APP }

class UploadOptions(
    val contentType: String,
    /** Only write a key that isn't taken; fails with `AlreadyExists` otherwise. S3 only. */
    val ifNoneMatch: Boolean = false,
    /** Serve the file to be shown, not downloaded, even when it's HTML. */
    val inline: Boolean = false,
    val onProgress: ((Double) -> Unit)? = null,
)

/**
 * Where a destination's files are written: straight to the bucket with this
 * computer's keys (`S3`), or through the Aktar app (`APP`).
 */
interface Storage {
    val kind: StorageKind
    fun publicURL(key: String): String

    /** Writes the bytes and returns the key they're under. */
    fun upload(key: String, data: ByteArray, options: UploadOptions): String
    fun objectExists(key: String): Boolean
    fun objectInfo(key: String): ObjectInfo?
}

/**
 * S3-compatible storage adapter: every provider (AWS S3, Cloudflare R2,
 * MinIO, Backblaze B2, DigitalOcean Spaces, custom) through one SigV4
 * client, the same as in the other Aktar apps. Calls block: run them off
 * the UI thread.
 */
class S3Client(
    private val config: DestinationConfig,
    private val credentials: StorageCredentials,
    private val http: HttpTransport,
) : Storage {
    override val kind = StorageKind.S3
    private val endpoint: ParsedEndpoint? = Endpoint.parse(config.endpoint)

    companion object {
        private const val REQUEST_TIMEOUT_MS = 60_000L

        /** A single PUT gets more time per byte than a listing. */
        private const val UPLOAD_TIMEOUT_MS = 10 * 60_000L
        private val IF_NONE_MATCH = mapOf("If-None-Match" to "*")
        const val SHORT_CACHE_CONTROL = "public, max-age=60"

        /** Files from this size on go up in parts, so a dropped connection costs one part, not the file. */
        const val MULTIPART_THRESHOLD = 32 * 1024 * 1024
        const val PART_SIZE = 16 * 1024 * 1024
        private const val PART_ATTEMPTS = 4

        private fun ok(response: HttpResponseData) = response.status in 200..299

        fun mapError(status: Int, body: String, bucket: String): StorageError {
            val code = (Xml.value(body, "Code") ?: "").lowercase()
            val message = Xml.value(body, "Message")
            if (status == 412 || code == "preconditionfailed" || code == "conditionalrequestconflict") {
                return StorageError(StorageErrorKind.AlreadyExists)
            }
            if (code == "nosuchbucket") return StorageError(StorageErrorKind.BucketNotFound(bucket))
            if (code == "invalidaccesskeyid" || code == "signaturedoesnotmatch" || code == "unauthorized" || status == 401) {
                return StorageError(StorageErrorKind.InvalidCredentials)
            }
            if (code == "accessdenied" || status == 403) return StorageError(StorageErrorKind.AccessDenied)
            val detail = listOfNotNull(Xml.value(body, "Code"), message).filter { it.isNotEmpty() }.joinToString(": ")
            if (status >= 500 && status != 501) {
                return StorageError(StorageErrorKind.Network(detail.ifEmpty { "HTTP $status" }))
            }
            return StorageError(StorageErrorKind.Unknown(detail.ifEmpty { "HTTP $status" }))
        }
    }

    private sealed class Body {
        /** Hashed into the signature. */
        class Text(val value: String) : Body()

        /** Sent with an unsigned payload. */
        class Bytes(val value: ByteArray) : Body()
    }

    private data class Target(val scheme: String, val host: String, val path: String)

    // Addressing

    private fun target(key: String?): Target {
        val endpoint = this.endpoint ?: throw StorageError(StorageErrorKind.Unknown("The endpoint URL is not valid."))
        val encodedKey = if (key == null) "" else SigV4.encodeKeyPath(key)
        if (config.forcePathStyle) {
            val path = "${endpoint.basePath}/${config.bucket}${if (key == null) "" else "/$encodedKey"}"
            return Target(endpoint.scheme, endpoint.host, path)
        }
        return Target(endpoint.scheme, "${config.bucket}.${endpoint.host}", "${endpoint.basePath}/$encodedKey")
    }

    private fun buildURL(target: Target, query: List<Pair<String, String>>): String {
        val qs = query.joinToString("&") { (k, v) -> "${SigV4.encodeRfc3986(k)}=${SigV4.encodeRfc3986(v)}" }
        return "${target.scheme}://${target.host}${target.path}${if (qs.isNotEmpty()) "?$qs" else ""}"
    }

    private fun send(
        method: String,
        key: String? = null,
        query: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        body: Body? = null,
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
    ): HttpResponseData {
        val target = target(key)
        val payloadHash = when (body) {
            null -> SigV4.EMPTY_PAYLOAD_HASH
            is Body.Text -> SigV4.sha256Hex(body.value)
            is Body.Bytes -> SigV4.UNSIGNED_PAYLOAD
        }
        val signed = SigV4.signRequest(
            SigV4.SignableRequest(method, target.host, target.path, query, headers, payloadHash),
            credentials,
            config.region,
        )
        val bytes = when (body) {
            null -> null
            is Body.Text -> body.value.toByteArray(Charsets.UTF_8)
            is Body.Bytes -> body.value
        }
        try {
            return http.send(HttpRequestData(buildURL(target, query), method, signed, bytes, timeoutMs))
        } catch (error: StorageError) {
            throw error
        } catch (_: HttpTimeoutException) {
            throw StorageError(StorageErrorKind.Network("The storage provider didn’t answer in time."))
        } catch (error: IOException) {
            // Only when no HTTP answer came back at all.
            throw StorageError(StorageErrorKind.Network(error.message ?: error.toString()))
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw StorageError(StorageErrorKind.Network(error.message ?: "Interrupted"))
        }
    }

    private fun fail(response: HttpResponseData): Nothing = throw mapError(response.status, response.text, config.bucket)

    override fun publicURL(key: String): String = PublicUrl.resolvePublicURL(config.publicBaseURL, key)

    // Operations

    fun testConnection(): ConnectionResult {
        val head = send("HEAD")
        if (!ok(head)) {
            if (head.status == 404) throw StorageError(StorageErrorKind.BucketNotFound(config.bucket))
            fail(head)
        }
        val testKey = "_aktar_test_${UUID.randomUUID().toString().take(8).uppercase()}.txt"
        val writable = try {
            ok(send("PUT", key = testKey, body = Body.Text("aktar connection test"), headers = mapOf("Content-Type" to "text/plain")))
        } catch (_: Exception) {
            false
        }
        var publicLink: PublicLinkCheck? = null
        if (writable && config.publicBaseURL.isNotBlank() && !config.isPrivate) {
            publicLink = probe(publicURL(testKey))
        }
        if (writable) {
            try {
                send("DELETE", key = testKey)
            } catch (_: Exception) {
                // The test file is harmless; nothing to do.
            }
        }
        return ConnectionResult(bucketReachable = true, writable = writable, publicLink = publicLink)
    }

    private fun probe(url: String): PublicLinkCheck = try {
        var response = http.send(HttpRequestData(url, "HEAD", emptyMap(), null, REQUEST_TIMEOUT_MS))
        if (response.status == 405 || response.status == 501) response = http.send(HttpRequestData(url, "GET", emptyMap(), null, REQUEST_TIMEOUT_MS))
        if (ok(response)) PublicLinkCheck.Reachable else PublicLinkCheck.Status(response.status)
    } catch (_: Exception) {
        PublicLinkCheck.NoResponse
    }

    private fun objectHeaders(key: String, contentType: String, inline: Boolean = false): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = contentType
        if (!inline) headers.putAll(ContentType.attachmentHeaders(key, contentType))
        if (config.shortCache == true) headers["Cache-Control"] = SHORT_CACHE_CONTROL
        return headers
    }

    /**
     * Uploads the bytes to `key`, in parts from [MULTIPART_THRESHOLD] on.
     * `ifNoneMatch` only writes a key that isn't taken and fails with
     * `AlreadyExists` otherwise.
     */
    override fun upload(key: String, data: ByteArray, options: UploadOptions): String {
        if (data.size >= MULTIPART_THRESHOLD) {
            uploadInParts(key, data, options)
            return key
        }
        options.onProgress?.invoke(0.0)
        val headers = objectHeaders(key, options.contentType, options.inline) + (if (options.ifNoneMatch) IF_NONE_MATCH else emptyMap())
        val response = send("PUT", key = key, body = Body.Bytes(data), headers = headers, timeoutMs = UPLOAD_TIMEOUT_MS)
        if (!ok(response)) fail(response)
        options.onProgress?.invoke(1.0)
        return key
    }

    private fun uploadInParts(key: String, data: ByteArray, options: UploadOptions) {
        val created = send(
            "POST",
            key = key,
            query = listOf("uploads" to ""),
            body = Body.Text(""),
            headers = objectHeaders(key, options.contentType, options.inline),
        )
        if (!ok(created)) fail(created)
        val uploadId = Xml.value(created.text, "UploadId")
        if (uploadId.isNullOrEmpty()) throw StorageError(StorageErrorKind.Unknown("CreateMultipartUpload: no UploadId"))

        val parts = ArrayList<Pair<Int, String>>()
        val count = (data.size + PART_SIZE - 1) / PART_SIZE
        try {
            for (index in 0 until count) {
                val partNumber = index + 1
                val chunk = data.copyOfRange(index * PART_SIZE, minOf(data.size, (index + 1) * PART_SIZE))
                parts.add(partNumber to uploadPart(key, uploadId, partNumber, chunk))
                options.onProgress?.invoke(partNumber.toDouble() / count)
            }
            completeMultipartUpload(key, uploadId, parts, options.ifNoneMatch)
        } catch (error: Throwable) {
            try {
                send("DELETE", key = key, query = listOf("uploadId" to uploadId))
            } catch (_: Exception) {
                // The provider cleans up abandoned uploads itself in the end.
            }
            throw error
        }
    }

    private fun uploadPart(key: String, uploadId: String, partNumber: Int, chunk: ByteArray): String {
        var lastError: Throwable? = null
        for (attempt in 1..PART_ATTEMPTS) {
            try {
                val response = send(
                    "PUT",
                    key = key,
                    query = listOf("partNumber" to partNumber.toString(), "uploadId" to uploadId),
                    body = Body.Bytes(chunk),
                    timeoutMs = UPLOAD_TIMEOUT_MS,
                )
                // A 5xx maps to a network error, the server having a moment, and is tried again.
                if (!ok(response)) fail(response)
                return response.header("ETag")
                    ?: throw StorageError(StorageErrorKind.Network("The provider didn’t confirm part $partNumber."))
            } catch (error: Throwable) {
                lastError = error
                val retryable = error is StorageError && error.isTransient
                if (!retryable || attempt == PART_ATTEMPTS) throw error
                Thread.sleep(1000L * (1L shl (attempt - 1)))
            }
        }
        throw lastError ?: IllegalStateException("unreachable")
    }

    private fun completeMultipartUpload(key: String, uploadId: String, parts: List<Pair<Int, String>>, ifNoneMatch: Boolean) {
        fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = "<CompleteMultipartUpload xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
            parts.joinToString("") { (number, etag) -> "<Part><PartNumber>$number</PartNumber><ETag>${escape(etag)}</ETag></Part>" } +
            "</CompleteMultipartUpload>"
        val headers = mapOf("Content-Type" to "application/xml") + (if (ifNoneMatch) IF_NONE_MATCH else emptyMap())
        val response = send("POST", key = key, query = listOf("uploadId" to uploadId), body = Body.Text(body), headers = headers, timeoutMs = 5 * 60_000L)
        if (!ok(response)) fail(response)
        // A failure can arrive inside a 200 response.
        if (response.text.contains("<Error>")) throw mapError(500, response.text, config.bucket)
    }

    /** The object's bytes, or null when it isn't there. */
    fun download(key: String): ByteArray? {
        val response = send("GET", key = key, timeoutMs = UPLOAD_TIMEOUT_MS)
        if (response.status == 404) return null
        if (!ok(response)) fail(response)
        return response.body
    }

    fun delete(key: String) {
        val response = send("DELETE", key = key)
        if (!ok(response) && response.status != 404) fail(response)
    }

    override fun objectExists(key: String): Boolean = objectInfo(key) != null

    /** Size and last write of exactly `key`, by listing (HEAD answers vary between providers). */
    override fun objectInfo(key: String): ObjectInfo? {
        val listing = listPage(key, null, null, maxKeys = 1, keepPrefix = true)
        val obj = listing.objects.firstOrNull()
        return if (obj != null && obj.key == key) ObjectInfo(obj.size, obj.lastModified) else null
    }

    /** S3 has no rename: a server-side copy, then the original is deleted. */
    fun move(sourceKey: String, destinationKey: String) {
        val response = send(
            "PUT",
            key = destinationKey,
            body = Body.Text(""),
            headers = mapOf("x-amz-copy-source" to "${config.bucket}/${SigV4.encodeKeyPath(sourceKey)}"),
        )
        if (!ok(response)) fail(response)
        if (response.text.contains("<Error>")) throw mapError(500, response.text, config.bucket)
        delete(sourceKey)
    }

    /** One level: the folders and the objects directly under `prefix`. */
    fun list(prefix: String, continuationToken: String? = null): BucketListing = listPage(prefix, continuationToken, "/")

    /** Every key under `prefix`, however deep, one page at a time. */
    fun listRecursively(prefix: String, continuationToken: String? = null): BucketListing = listPage(prefix, continuationToken, null)

    /** All keys under `prefix`, following every page. */
    fun listAll(prefix: String): List<BucketObject> {
        val objects = ArrayList<BucketObject>()
        var token: String? = null
        do {
            val page = listRecursively(prefix, token)
            objects.addAll(page.objects)
            token = page.nextContinuationToken
        } while (!token.isNullOrEmpty())
        return objects
    }

    /**
     * One ListObjectsV2 page. The prefix itself is left out (it's the folder
     * being listed) unless `keepPrefix`, for looking up exactly one key.
     */
    private fun listPage(prefix: String, continuationToken: String?, delimiter: String?, maxKeys: Int = 1000, keepPrefix: Boolean = false): BucketListing {
        val query = mutableListOf("list-type" to "2", "max-keys" to maxKeys.toString())
        if (!delimiter.isNullOrEmpty()) query.add("delimiter" to delimiter)
        if (prefix.isNotEmpty()) query.add("prefix" to prefix)
        if (!continuationToken.isNullOrEmpty()) query.add("continuation-token" to continuationToken)
        val response = send("GET", query = query)
        if (!ok(response)) fail(response)
        val xml = response.text
        val folders = Xml.blocks(xml, "CommonPrefixes").flatMap { Xml.values(it, "Prefix") }.toMutableList()
        val objects = ArrayList<BucketObject>()
        for (block in Xml.blocks(xml, "Contents")) {
            val key = Xml.value(block, "Key")
            if (key.isNullOrEmpty() || (key == prefix && !keepPrefix)) continue
            if (key.endsWith("/")) {
                if (delimiter.isNullOrEmpty()) folders.add(key)
                continue
            }
            val lastModified = Xml.value(block, "LastModified")?.let {
                try {
                    Instant.parse(it).toEpochMilli()
                } catch (_: Exception) {
                    null
                }
            }
            objects.add(BucketObject(key, Xml.value(block, "Size")?.toLongOrNull() ?: 0L, lastModified))
        }
        val truncated = Xml.value(xml, "IsTruncated") == "true"
        return BucketListing(prefix, folders, objects, if (truncated) Xml.value(xml, "NextContinuationToken") else null)
    }

    /** A presigned GET URL: works for private buckets, computed here without a request. */
    fun temporaryURL(key: String, expiresInSeconds: Long, date: Instant = Instant.now()): String {
        val target = target(key)
        return SigV4.presignUrl(SigV4.PresignTarget("GET", target.scheme, target.host, target.path), credentials, config.region, expiresInSeconds, date)
    }

    fun temporaryLink(key: String, seconds: Long): String = temporaryURL(key, seconds.coerceIn(60, 604_800))
}
