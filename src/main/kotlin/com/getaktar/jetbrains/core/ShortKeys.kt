package com.getaktar.jetbrains.core

import java.security.SecureRandom

/**
 * The {short} code: 7 characters of 0-9, A-Z and a-z (62^7, about 3.5
 * trillion). Bytes of 248 and up are drawn again, so `value % 62` favors no
 * character. Same as `ShortCode` in the Mac app and the other Aktar apps.
 */
object ShortKeys {
    const val SHORT_CODE_LENGTH = 7
    const val SHORT_CODE_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    const val MAX_SHORT_KEY_ATTEMPTS = 5

    private val random = SecureRandom()

    private fun secureRandomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun makeShortCode(randomBytes: (Int) -> ByteArray = ::secureRandomBytes): String {
        val code = StringBuilder()
        while (code.length < SHORT_CODE_LENGTH) {
            for (b in randomBytes(SHORT_CODE_LENGTH)) {
                val byte = b.toInt() and 0xff
                if (byte < 248 && code.length < SHORT_CODE_LENGTH) code.append(SHORT_CODE_ALPHABET[byte % SHORT_CODE_ALPHABET.length])
            }
        }
        return code.toString()
    }

    /**
     * A {short} code that only depends on the file's contents: the same
     * alphabet and length, read from the SHA-256 (hex) the way [makeShortCode]
     * reads random bytes.
     */
    fun shortCodeFromHash(sha256Hex: String): String {
        val code = StringBuilder()
        var i = 0
        while (i + 1 < sha256Hex.length && code.length < SHORT_CODE_LENGTH) {
            val byte = sha256Hex.substring(i, i + 2).toIntOrNull(16)
            if (byte != null && byte < 248) code.append(SHORT_CODE_ALPHABET[byte % SHORT_CODE_ALPHABET.length])
            i += 2
        }
        while (code.length < SHORT_CODE_LENGTH) code.append('0')
        return code.toString()
    }

    fun usesShortCode(template: String): Boolean = template.contains("{short}")

    /** Amazon S3 and Cloudflare R2 honor `If-None-Match: *` on a PUT and on completing a multipart upload. */
    fun usesConditionalWrites(preset: ProviderPreset): Boolean = preset == ProviderPreset.AMAZON_S3 || preset == ProviderPreset.CLOUDFLARE_R2

    /**
     * Writes a key with a random {short} without replacing a file that already
     * has it, exactly as the other Aktar apps do: a conditional write where the
     * provider supports one, otherwise asking first. A taken key gets a whole
     * new key, and after [MAX_SHORT_KEY_ATTEMPTS] the upload fails rather than
     * replacing anything.
     */
    fun <T> writeShortKey(
        firstKey: String,
        conditional: Boolean,
        newKey: () -> String,
        exists: (String) -> Boolean,
        write: (key: String, conditional: Boolean) -> T,
    ): T {
        var key = firstKey
        for (attempt in 1..MAX_SHORT_KEY_ATTEMPTS) {
            if (attempt > 1) key = newKey()
            if (!conditional) {
                val taken = try {
                    exists(key)
                } catch (error: StorageError) {
                    if (error.detail != StorageErrorKind.AccessDenied) throw error
                    false
                }
                if (taken) continue
            }
            try {
                return write(key, conditional)
            } catch (error: StorageError) {
                if (error.detail == StorageErrorKind.AlreadyExists) continue
                throw error
            }
        }
        throw StorageError(StorageErrorKind.NoFreeShortKey(MAX_SHORT_KEY_ATTEMPTS))
    }
}
