package com.getaktar.jetbrains.core

/** The storage providers, under the IDs the other Aktar apps use. */
enum class ProviderPreset(val id: String, val displayName: String) {
    CLOUDFLARE_R2("cloudflareR2", "Cloudflare R2"),
    AMAZON_S3("amazonS3", "Amazon S3"),
    MINIO("minIO", "MinIO"),
    BACKBLAZE_B2("backblazeB2", "Backblaze B2"),
    DIGITALOCEAN_SPACES("digitalOceanSpaces", "DigitalOcean Spaces"),
    CUSTOM_S3("customS3", "Other S3-compatible");

    val defaultRegion: String get() = if (this == AMAZON_S3) "us-east-1" else "auto"

    /** MinIO deployments commonly run without DNS-based virtual-hosted buckets. */
    val defaultForcePathStyle: Boolean get() = this == MINIO

    companion object {
        fun fromId(id: String?): ProviderPreset? = entries.firstOrNull { it.id == id }
    }
}

fun deriveR2Endpoint(accountID: String): String = "https://${accountID.trim()}.r2.cloudflarestorage.com"

/**
 * Where uploads go. The field names match `DestinationConfig` in the Mac,
 * Windows, iOS and Android apps, so a destination imported from any of them
 * means the same thing here. The keys are never part of it: they live in the
 * IDE's password safe.
 */
data class DestinationConfig(
    val id: String,
    val name: String,
    val preset: ProviderPreset,
    val accountID: String? = null,
    val endpoint: String,
    val region: String,
    val bucket: String,
    val publicBaseURL: String,
    /** The destination's own path template, as set in the Aktar app. */
    val objectPathTemplate: String,
    val forcePathStyle: Boolean,
    /** Uploads here are sent with a one-minute cache time. */
    val shortCache: Boolean? = null,
    /** The bucket isn't readable by the public. */
    val isPrivate: Boolean = false,
    /** Came from the Aktar app on this computer; used through it. */
    val fromApp: Boolean = false,
    /**
     * The app's kind for a destination that isn't S3: "webdav", "sftp",
     * "http" (a Custom Uploader), "ftp", "scp", "github", "immich", "pcloud"
     * or "local".
     */
    val appKind: String? = null,
    /** The app's preset, or its upload provider ("imgur"), to name it: "nextcloud", "ftps", "localFolder" and so on. */
    val appProvider: String? = null,
    /**
     * The app says links can be made from a key and the Public Base URL.
     * When false (a Nextcloud share link, pCloud, Immich, a Custom Uploader),
     * the plugin never builds a link itself: only the app's link is used.
     */
    val appKeyLinks: Boolean = true,
)

data class StorageCredentials(
    val accessKeyId: String,
    val secretAccessKey: String,
    val sessionToken: String? = null,
)

/** The outcome of opening a link the way someone it's shared with would. */
sealed class PublicLinkCheck {
    object Reachable : PublicLinkCheck()
    data class Status(val status: Int) : PublicLinkCheck()
    object NoResponse : PublicLinkCheck()
}

data class ConnectionResult(val bucketReachable: Boolean, val writable: Boolean, val publicLink: PublicLinkCheck?)

data class BucketObject(val key: String, val size: Long, val lastModified: Long?)

data class BucketListing(val prefix: String, val folders: List<String>, val objects: List<BucketObject>, val nextContinuationToken: String?)

data class ObjectInfo(val size: Long, val lastModified: Long?)

sealed class StorageErrorKind {
    object InvalidCredentials : StorageErrorKind()
    data class BucketNotFound(val bucket: String) : StorageErrorKind()
    object AccessDenied : StorageErrorKind()
    data class Network(val message: String) : StorageErrorKind()
    data class CredentialsMissing(val destination: String) : StorageErrorKind()
    object AlreadyExists : StorageErrorKind()
    data class NoFreeShortKey(val attempts: Int) : StorageErrorKind()
    data class Unknown(val message: String) : StorageErrorKind()
}

class StorageError(val detail: StorageErrorKind) : Exception(describe(detail)) {
    /** Worth trying again later: the network, not the request, failed. */
    val isTransient: Boolean get() = detail is StorageErrorKind.Network

    companion object {
        fun describe(detail: StorageErrorKind): String = when (detail) {
            StorageErrorKind.InvalidCredentials -> "Could not authenticate. Check your Access Key ID and Secret Access Key."
            is StorageErrorKind.BucketNotFound -> "Bucket “${detail.bucket}” could not be found."
            StorageErrorKind.AccessDenied -> "Connected, but this key cannot upload files."
            is StorageErrorKind.Network -> "No connection to the storage provider. ${detail.message}"
            is StorageErrorKind.CredentialsMissing -> "The keys for “${detail.destination}” aren’t on this device yet."
            StorageErrorKind.AlreadyExists -> "A file with this name is already in the bucket."
            is StorageErrorKind.NoFreeShortKey -> "Couldn’t find an unused short name after ${detail.attempts} tries. Nothing was overwritten."
            is StorageErrorKind.Unknown -> detail.message
        }
    }
}

fun objectName(key: String): String = key.removeSuffix("/").split('/').last()

fun errorMessage(error: Throwable): String = error.message ?: error.toString()
