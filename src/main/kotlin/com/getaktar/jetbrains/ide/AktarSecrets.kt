package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.core.Json
import com.getaktar.jetbrains.core.StorageCredentials
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe

/**
 * Storage keys and the Aktar app token, in the IDE's password safe (by
 * default the macOS Keychain, the Secret Service on Linux and an encrypted
 * KeePass database on Windows). Never in settings files. Password safe
 * calls can block: call these off the UI thread.
 */
object AktarSecrets {
    private const val SUBSYSTEM = "Aktar"

    private fun destinationAttributes(destinationId: String) =
        CredentialAttributes(generateServiceName(SUBSYSTEM, "destination-" + destinationId.lowercase().replace(Regex("[^a-z0-9-]"), "")))

    private val tokenAttributes get() = CredentialAttributes(generateServiceName(SUBSYSTEM, "app-token"))

    fun credentials(destinationId: String): StorageCredentials? {
        val stored = PasswordSafe.instance.get(destinationAttributes(destinationId)) ?: return null
        val raw = stored.getPasswordAsString() ?: return null
        return try {
            val parsed = Json.parse(raw) as? Map<*, *> ?: return null
            val accessKeyId = parsed["accessKeyId"] as? String
            val secretAccessKey = parsed["secretAccessKey"] as? String
            if (accessKeyId.isNullOrEmpty() || secretAccessKey.isNullOrEmpty()) null
            else StorageCredentials(accessKeyId, secretAccessKey, parsed["sessionToken"] as? String)
        } catch (_: Json.ParseException) {
            null
        }
    }

    fun setCredentials(destinationId: String, credentials: StorageCredentials) {
        val value = linkedMapOf<String, Any?>(
            "accessKeyId" to credentials.accessKeyId.trim(),
            "secretAccessKey" to credentials.secretAccessKey.trim(),
        )
        if (!credentials.sessionToken.isNullOrEmpty()) value["sessionToken"] = credentials.sessionToken.trim()
        PasswordSafe.instance.set(destinationAttributes(destinationId), Credentials(credentials.accessKeyId.trim(), Json.stringify(value)))
    }

    fun removeCredentials(destinationId: String) {
        PasswordSafe.instance.set(destinationAttributes(destinationId), null)
    }

    fun appToken(): String? = PasswordSafe.instance.getPassword(tokenAttributes)?.takeIf { it.isNotBlank() }

    fun setAppToken(token: String?) {
        PasswordSafe.instance.set(tokenAttributes, token?.let { Credentials("aktar", it) })
    }
}
