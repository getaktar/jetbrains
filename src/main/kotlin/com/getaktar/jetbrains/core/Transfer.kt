package com.getaktar.jetbrains.core

import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Opening a destination shared from an Aktar app ("Share destination" on
 * Mac, Windows, iOS or Android), format v1:
 *
 *   bytes = [version 0x01] [salt: 16] [nonce: 12] [ciphertext || tag: 16]
 *   link  = "aktar://import#" + base64url(bytes)
 *
 * The key comes from the 12-character transfer code shown on the sending
 * device (PBKDF2-SHA256, 20,000 rounds) and the payload is AES-256-GCM. The
 * same as in the other Aktar apps, and checked against the same test vectors.
 */
object Transfer {
    const val TRANSFER_LINK_PREFIX = "aktar://import#"
    private const val VERSION = 1
    private const val SALT_LENGTH = 16
    private const val NONCE_LENGTH = 12
    private const val TAG_LENGTH = 16
    private const val KDF_ITERATIONS = 20_000
    private const val TRANSFER_DEFAULT_OBJECT_PATH = "{year}/{month}/{uuid}.{ext}"
    private val AAD = "aktar-transfer-v1".toByteArray(Charsets.UTF_8)
    private const val CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val CODE_LENGTH = 12
    private const val CLOCK_SKEW_SECONDS = 300

    enum class ErrorKind { NOT_AKTAR, NEWER_VERSION, WRONG_CODE, EXPIRED }

    class TransferError(val kind: ErrorKind) : Exception(kind.name) {
        override val message: String
            get() = when (kind) {
                ErrorKind.NOT_AKTAR -> "This isn’t an Aktar transfer link."
                ErrorKind.NEWER_VERSION -> "This link is from a newer Aktar. Update the plugin and try again."
                ErrorKind.WRONG_CODE -> "That code doesn’t open this link. Check it on the other device."
                ErrorKind.EXPIRED -> "This link has expired. Share the destination again on the other device."
            }
    }

    data class Payload(val destination: DestinationConfig, val credentials: StorageCredentials)

    private val WHITESPACE_OR_DASH = Regex("(?U)[\\s-]")
    private val NOT_ALPHANUMERIC = Regex("[^A-Z0-9]")

    /** O, I and L read as 0, 1 and 1; null unless 12 characters of the alphabet remain. */
    fun normalizeTransferCode(input: String): String? {
        val code = input.uppercase().replace(WHITESPACE_OR_DASH, "").replace('O', '0').replace('I', '1').replace('L', '1')
        if (code.length != CODE_LENGTH) return null
        return if (code.all { CODE_ALPHABET.indexOf(it) >= 0 }) code else null
    }

    fun formatTransferCodeInput(input: String): String {
        val code = input.uppercase().replace(NOT_ALPHANUMERIC, "").take(CODE_LENGTH)
        return if (code.isEmpty()) code else code.chunked(4).joinToString("-")
    }

    private val LINK_START = Regex("^aktar://import/?#", RegexOption.IGNORE_CASE)
    private val LINK = Regex("^aktar://import/?#(.*)\\z", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun looksLikeTransferLink(text: String): Boolean = LINK_START.containsMatchIn(text.trim())

    /** The envelope bytes of a link (or just its base64url part). */
    fun parseTransferLink(input: String): ByteArray {
        val text = input.trim()
        val match = LINK.find(text)
        val bytes = base64urlToBytes(match?.groupValues?.get(1) ?: text)
        if (bytes == null || bytes.size < 1 + SALT_LENGTH + NONCE_LENGTH + TAG_LENGTH) throw TransferError(ErrorKind.NOT_AKTAR)
        val version = bytes[0].toInt() and 0xff
        if (version > VERSION) throw TransferError(ErrorKind.NEWER_VERSION)
        if (version != VERSION) throw TransferError(ErrorKind.NOT_AKTAR)
        return bytes
    }

    /**
     * Decrypts a link with the code the user typed. Throws `WRONG_CODE` for a
     * code that doesn't fit, `NOT_AKTAR` / `NEWER_VERSION` for the link itself
     * and `EXPIRED` an hour after the link was made.
     */
    fun openTransfer(link: String, codeInput: String, now: Long = System.currentTimeMillis() / 1000): Payload {
        val bytes = parseTransferLink(link)
        val code = normalizeTransferCode(codeInput) ?: throw TransferError(ErrorKind.WRONG_CODE)
        val salt = bytes.copyOfRange(1, 1 + SALT_LENGTH)
        val nonce = bytes.copyOfRange(1 + SALT_LENGTH, 1 + SALT_LENGTH + NONCE_LENGTH)
        val sealed = bytes.copyOfRange(1 + SALT_LENGTH + NONCE_LENGTH, bytes.size)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(code.toCharArray(), salt, KDF_ITERATIONS, 256))
            .encoded
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_LENGTH * 8, nonce))
            cipher.updateAAD(AAD)
            cipher.doFinal(sealed)
        } catch (_: Exception) {
            throw TransferError(ErrorKind.WRONG_CODE)
        }
        val json = try {
            Json.parse(String(plaintext, Charsets.UTF_8))
        } catch (_: Json.ParseException) {
            throw TransferError(ErrorKind.NOT_AKTAR)
        }
        return decodePayload(json, now)
    }

    private val UUID_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\z", RegexOption.IGNORE_CASE)

    private fun nonEmptyString(value: Any?): String? = if (value is String && value.trim() != "") value else null

    /**
     * The parts of a transferred destination the plugin uses. Settings that
     * only the apps act on (hooks, routing, image processing, short links) are
     * left out rather than half-honored.
     */
    fun decodePayload(json: Any?, now: Long = System.currentTimeMillis() / 1000): Payload {
        if (json !is Map<*, *>) throw TransferError(ErrorKind.NOT_AKTAR)
        val v = json["v"]
        if (v is Double && v > VERSION) throw TransferError(ErrorKind.NEWER_VERSION)
        if (!(v is Double && v == VERSION.toDouble())) throw TransferError(ErrorKind.NOT_AKTAR)
        val expiresAt = json["expiresAt"]
        if (expiresAt is Double && expiresAt.isFinite() && now > expiresAt + CLOCK_SKEW_SECONDS) {
            throw TransferError(ErrorKind.EXPIRED)
        }
        val d = json["destination"]
        val c = json["credentials"]
        if (d !is Map<*, *> || c !is Map<*, *>) throw TransferError(ErrorKind.NOT_AKTAR)

        val rawId = d["id"]
        val id = if (rawId is String && UUID_PATTERN.matches(rawId)) rawId.uppercase() else null
        val name = nonEmptyString(d["name"])
        val preset = ProviderPreset.fromId(d["preset"] as? String)
        val endpoint = nonEmptyString(d["endpoint"])
        val bucket = nonEmptyString(d["bucket"])
        val publicBaseURL = nonEmptyString(d["publicBaseURL"])
        val accessKeyId = nonEmptyString(c["accessKeyId"])
        val secretAccessKey = nonEmptyString(c["secretAccessKey"])
        if (id == null || name == null || preset == null || endpoint == null || bucket == null || publicBaseURL == null || accessKeyId == null || secretAccessKey == null) {
            throw TransferError(ErrorKind.NOT_AKTAR)
        }
        val sessionToken = nonEmptyString(c["sessionToken"])
        return Payload(
            destination = DestinationConfig(
                id = id,
                name = name,
                preset = preset,
                accountID = nonEmptyString(d["accountID"]),
                endpoint = endpoint,
                region = nonEmptyString(d["region"]) ?: preset.defaultRegion,
                bucket = bucket,
                publicBaseURL = publicBaseURL,
                objectPathTemplate = nonEmptyString(d["objectPathTemplate"]) ?: TRANSFER_DEFAULT_OBJECT_PATH,
                forcePathStyle = (d["forcePathStyle"] as? Boolean) ?: preset.defaultForcePathStyle,
                shortCache = d["shortCache"] as? Boolean,
            ),
            credentials = StorageCredentials(accessKeyId, secretAccessKey, sessionToken),
        )
    }

    private const val BASE64URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val BASE64URL_TEXT = Regex("^[A-Za-z0-9_-]*\\z")

    fun base64urlToBytes(text: String): ByteArray? {
        if (!BASE64URL_TEXT.matches(text) || text.length % 4 == 1) return null
        val bytes = ByteArray((text.length * 3) / 4)
        var buffer = 0
        var bits = 0
        var index = 0
        for (char in text) {
            buffer = (buffer shl 6) or BASE64URL_ALPHABET.indexOf(char)
            bits += 6
            if (bits >= 8) {
                bits -= 8
                bytes[index++] = ((buffer shr bits) and 0xff).toByte()
            }
        }
        return bytes
    }
}
