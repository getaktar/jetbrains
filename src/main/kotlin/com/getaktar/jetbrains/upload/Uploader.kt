package com.getaktar.jetbrains.upload

import com.getaktar.jetbrains.core.ContentType
import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.Exif
import com.getaktar.jetbrains.core.ObjectKey
import com.getaktar.jetbrains.core.ShortKeys
import com.getaktar.jetbrains.core.WorkspaceContext
import com.getaktar.jetbrains.s3.SigV4
import com.getaktar.jetbrains.s3.Storage
import com.getaktar.jetbrains.s3.StorageKind
import com.getaktar.jetbrains.s3.UploadOptions
import java.time.LocalDateTime

/** Turns a photo into what's uploaded (smaller, another format), or null to keep it. */
typealias ImageProcessor = (data: ByteArray, filename: String) -> Pair<ByteArray, String>?

class UploadRequest(
    val data: ByteArray,
    val filename: String,
    val destination: DestinationConfig,
    val client: Storage,
    /** The path template to use: the plugin's setting, or the destination's own. */
    val template: String,
    val workspace: WorkspaceContext,
    val removeLocation: Boolean,
    val processImage: ImageProcessor? = null,
    /** The key only depends on the original file (its bytes and `date`), and what's already under it is reused. */
    val stable: Boolean = false,
    /** The date that goes into {year}, {month}...; now when not given. */
    val date: LocalDateTime? = null,
    val onProgress: ((Double) -> Unit)? = null,
)

data class UploadOutcome(
    val key: String,
    val url: String,
    /** The name it went up as: different from the file's when it was converted. */
    val filename: String,
    val byteSize: Int,
    /** The file was already in the bucket and wasn't sent again. */
    val reused: Boolean,
    val locationRemoved: Boolean,
)

object Uploader {
    /** A template that can give two files the same key. */
    private fun mayCollide(template: String): Boolean = listOf("{short}", "{uuid}", "{random}", "{sha256}").none { template.contains(it) }

    /** Keys being written now, by destination: not in the bucket yet, but taken. */
    private val beingWritten = HashSet<Pair<String, String>>()

    /** The key when neither the bucket nor an upload on its way has it, taken until [writeToFreeKey] is done. */
    private fun take(client: Storage, destination: DestinationConfig, key: String): Boolean {
        val entry = destination.id to key
        synchronized(beingWritten) { if (!beingWritten.add(entry)) return false }
        var free = false
        try {
            free = !client.objectExists(key)
        } finally {
            if (!free) release(destination, key)
        }
        return free
    }

    private fun release(destination: DestinationConfig, key: String) {
        synchronized(beingWritten) { beingWritten.remove(destination.id to key) }
    }

    /** Writes under `key`, or the next free name. Uploads going on at the same time never pick the same one. */
    private fun <T> writeToFreeKey(client: Storage, destination: DestinationConfig, key: String, write: (String) -> T): T {
        val free = availableKey(client, destination, key)
        try {
            return write(free)
        } finally {
            release(destination, free)
        }
    }

    /** "a.png" taken: "a 2.png", "a 3.png"... as the Mac app names copies in the bucket browser. */
    private fun availableKey(client: Storage, destination: DestinationConfig, key: String): String {
        if (take(client, destination, key)) return key
        val slash = key.lastIndexOf('/')
        val dot = key.lastIndexOf('.')
        val hasExtension = dot > slash + 1
        val base = if (hasExtension) key.substring(0, dot) else key
        val extension = if (hasExtension) key.substring(dot) else ""
        for (n in 2..1000) {
            val candidate = "$base $n$extension"
            if (take(client, destination, candidate)) return candidate
        }
        throw IllegalStateException("No free name")
    }

    private val CONTENT_ADDRESSED = Regex("\\{(short|sha256)\\}")

    /**
     * One file into the bucket: its location taken out if it's a photo, a key
     * from the template, and the same care the Aktar apps take never to
     * replace someone else's file.
     */
    fun uploadFile(request: UploadRequest): UploadOutcome {
        val client = request.client
        val template = request.template
        // Hashed before anything changes the bytes: processing isn't the same on every device.
        val originalHash = if (request.stable || template.contains("{sha256}")) SigV4.sha256Hex(request.data) else null
        var data = request.data
        var filename = request.filename
        var locationRemoved = false
        if (ContentType.isImageFilename(filename)) {
            val processed = request.processImage?.invoke(data, filename)
            if (processed != null) {
                data = processed.first
                filename = processed.second
                locationRemoved = request.removeLocation
            } else if (request.removeLocation) {
                val stripped = Exif.stripLocation(data)
                data = stripped.data
                locationRemoved = stripped.removed
            }
        }
        // Text is sent as UTF-8 when it is, so a browser doesn't guess another encoding (like the apps).
        val bareType = ContentType.resolveContentType(filename)
        val contentType =
            if (ContentType.wantsCharset(bareType) && data.size <= ContentType.MAX_CHARSET_CHECK_BYTES && ContentType.isValidUTF8(data)) ContentType.withUTF8Charset(bareType)
            else bareType
        val date = request.date ?: LocalDateTime.now()
        val firstKey = if (request.stable) {
            ObjectKey.generateObjectKey(template, filename, date, request.workspace, originalHash)
        } else {
            ObjectKey.generateObjectKey(template, filename, date, request.workspace, if (template.contains("{sha256}")) originalHash else null)
        }
        val finalData = data
        val finalName = filename
        fun done(key: String, reused: Boolean) = UploadOutcome(key, client.publicURL(key), finalName, finalData.size, reused, locationRemoved)

        if (request.stable) {
            val existing = client.objectInfo(firstKey)
            // A key made from the file's contents is the same file; a {filename} key may be another one.
            val contentAddressed = CONTENT_ADDRESSED.containsMatchIn(template)
            if (existing != null && (contentAddressed || existing.size == data.size.toLong())) {
                request.onProgress?.invoke(1.0)
                return done(firstKey, true)
            }
            val write = { key: String -> done(client.upload(key, data, UploadOptions(contentType, onProgress = request.onProgress)), false) }
            return if (existing != null && client.kind == StorageKind.S3) writeToFreeKey(client, request.destination, firstKey, write) else write(firstKey)
        }

        // The app never replaces a file: it picks "name 2" itself when the key is taken.
        if (client.kind == StorageKind.APP) {
            return done(client.upload(firstKey, data, UploadOptions(contentType, onProgress = request.onProgress)), false)
        }

        if (ShortKeys.usesShortCode(template)) {
            return ShortKeys.writeShortKey(
                firstKey = firstKey,
                conditional = ShortKeys.usesConditionalWrites(request.destination.preset),
                newKey = { ObjectKey.generateObjectKey(template, finalName, date, request.workspace, null) { ShortKeys.makeShortCode() } },
                exists = { client.objectExists(it) },
                write = { key, conditional ->
                    done(client.upload(key, finalData, UploadOptions(contentType, ifNoneMatch = conditional, onProgress = request.onProgress)), false)
                },
            )
        }

        val write = { key: String -> done(client.upload(key, data, UploadOptions(contentType, onProgress = request.onProgress)), false) }
        return if (mayCollide(template)) writeToFreeKey(client, request.destination, firstKey, write) else write(firstKey)
    }
}
