package com.getaktar.jetbrains.bridge

import com.getaktar.jetbrains.core.Hex
import com.getaktar.jetbrains.core.Json
import com.getaktar.jetbrains.s3.SigV4
import java.io.File
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration

/**
 * The Aktar app's local API on this computer (Mac 0.18.0 / Windows 0.11.0
 * and later), the same one the CLI, the Raycast extension and the VS Code
 * extension use. Aktar keeps the storage keys; this only sends files to it
 * on 127.0.0.1.
 */
object AppApi {
    const val DEFAULT_PORT = 47913
    const val HELLO_PREFIX = "aktar-hello-v1:"

    /** The proof the app has to give: HMAC-SHA256 of the nonce, keyed with the token. */
    fun helloProof(token: String, nonce: String): String =
        Hex.encode(SigV4.hmac(token.toByteArray(Charsets.UTF_8), "$HELLO_PREFIX$nonce"))

    private val APP_TOKEN = Regex("^[0-9a-f]{32,128}\\z", RegexOption.IGNORE_CASE)

    /** Only the token format the apps hand out: hex, 32 to 128 characters. */
    fun isAppToken(text: String): Boolean = APP_TOKEN.matches(text.trim())

    /** Where `aktar login` keeps the CLI's connection on this computer. */
    fun cliConfigPath(
        osName: String = System.getProperty("os.name") ?: "",
        env: Map<String, String> = System.getenv(),
        home: String = System.getProperty("user.home") ?: "",
    ): String {
        val windows = osName.lowercase().startsWith("windows")
        return if (windows) {
            val appData = env["APPDATA"] ?: File(File(home, "AppData"), "Roaming").path
            File(File(appData, "aktar"), "cli.json").path
        } else {
            val config = env["XDG_CONFIG_HOME"]?.takeIf { it.isNotEmpty() } ?: File(home, ".config").path
            File(File(config, "aktar"), "cli.json").path
        }
    }

    /** The connection `aktar login` saved for the CLI, if there is one. */
    fun readCliConnection(path: String = cliConfigPath()): AppConnection? = try {
        val saved = Json.parse(File(path).readText(Charsets.UTF_8)) as? Map<*, *>
        val token = saved?.get("token") as? String
        if (token == null || !isAppToken(token)) {
            null
        } else {
            val port = (saved["port"] as? Double)?.toInt() ?: DEFAULT_PORT
            AppConnection(port, token)
        }
    } catch (_: Exception) {
        null
    }

    fun constantTimeEqual(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

data class AppConnection(val port: Int, val token: String)

data class AppStatus(val app: String, val version: String, val apiVersion: Int, val defaultDestinationId: String?)

data class AppDestination(
    val id: String,
    val name: String,
    /** "s3", "webdav", "sftp" or "http" (a Custom Uploader). Older apps leave it out: "s3". */
    val kind: String = "s3",
    val provider: String,
    val providerName: String,
    val bucket: String,
    val publicBaseURL: String,
    val isDefault: Boolean,
)

data class AppUpload(val id: String, val filename: String, val objectKey: String, val url: String, val destinationId: String, val size: Long)

enum class AppErrorKind { NOT_RUNNING, UNAUTHORIZED, UNVERIFIED, FAILED }

class AppError(val kind: AppErrorKind, message: String, val status: Int? = null) : Exception(message)

/** Talks to the app with plain HTTP on 127.0.0.1, never through a proxy and without an Origin header. */
class AppClient(val connection: AppConnection) {
    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .proxy(HttpClient.Builder.NO_PROXY)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    @Volatile
    private var verified = false
    private val random = SecureRandom()

    companion object {
        private const val REQUEST_TIMEOUT_MS = 30_000L
    }

    /**
     * The app proves it has the token before the token is sent, so a program
     * squatting the port while Aktar isn't running never gets it, or a file.
     */
    @Synchronized
    fun verify() {
        if (verified) return
        hello()
        verified = true
    }

    private fun hello() {
        val nonce = Hex.encode(ByteArray(32).also { random.nextBytes(it) })
        val reply = try {
            request("GET", "hello", query = mapOf("nonce" to nonce), anonymous = true)
        } catch (error: AppError) {
            if (error.kind != AppErrorKind.NOT_RUNNING && error.status != null) {
                throw AppError(AppErrorKind.UNVERIFIED, "This Aktar is too old to connect. Update to Aktar for Mac 0.18.0 or Windows 0.11.0 or later.", error.status)
            }
            throw error
        }
        val proof = (reply["proof"] as? String)?.lowercase() ?: ""
        if (reply["app"] != "Aktar" || !Regex("^[0-9a-f]{64}\\z").matches(proof) || !AppApi.constantTimeEqual(proof, AppApi.helloProof(connection.token, nonce))) {
            throw AppError(
                AppErrorKind.UNVERIFIED,
                "The app on port ${connection.port} couldn’t prove it’s Aktar, so nothing was sent. Connect again from Tools > Aktar > Connect to the Aktar App.",
            )
        }
    }

    fun status(): AppStatus {
        val reply = request("GET", "status")
        return AppStatus(
            app = reply["app"] as? String ?: "",
            version = reply["version"] as? String ?: "",
            apiVersion = (reply["apiVersion"] as? Double)?.toInt() ?: 0,
            defaultDestinationId = reply["defaultDestinationId"] as? String,
        )
    }

    fun destinations(): List<AppDestination> {
        val list = request("GET", "destinations")["destinations"] as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val d = item as? Map<*, *> ?: return@mapNotNull null
            val id = d["id"] as? String ?: return@mapNotNull null
            AppDestination(
                id = id,
                name = d["name"] as? String ?: "",
                kind = d["kind"] as? String ?: "s3",
                provider = d["provider"] as? String ?: "",
                providerName = d["providerName"] as? String ?: "",
                bucket = d["bucket"] as? String ?: "",
                publicBaseURL = d["publicBaseURL"] as? String ?: "",
                isDefault = d["isDefault"] as? Boolean ?: false,
            )
        }
    }

    /**
     * Uploads the way a file dropped on Aktar would go: named by the
     * destination's own path template, with its image processing, short links
     * and hooks, and listed in Aktar's history.
     */
    fun upload(destinationId: String, filename: String, data: ByteArray): AppUpload {
        val reply = request("POST", "uploads", query = mapOf("destinationId" to destinationId, "filename" to filename), body = data, timeoutMs = 0)
        val u = reply["upload"] as? Map<*, *> ?: throw AppError(AppErrorKind.FAILED, "Aktar didn’t describe the upload.")
        return AppUpload(
            id = u["id"] as? String ?: "",
            filename = u["filename"] as? String ?: "",
            objectKey = u["objectKey"] as? String ?: "",
            url = u["url"] as? String ?: throw AppError(AppErrorKind.FAILED, "Aktar didn’t return a link."),
            destinationId = u["destinationId"] as? String ?: destinationId,
            size = (u["size"] as? Double)?.toLong() ?: data.size.toLong(),
        )
    }

    private fun formEncode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    private fun request(
        method: String,
        route: String,
        query: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        anonymous: Boolean = false,
        timeoutMs: Long = REQUEST_TIMEOUT_MS,
    ): Map<*, *> {
        if (!anonymous) verify()
        val search = query.entries.joinToString("&") { (k, v) -> "${formEncode(k)}=${formEncode(v)}" }
        val uri = URI.create("http://127.0.0.1:${connection.port}/v1/$route${if (search.isNotEmpty()) "?$search" else ""}")
        val builder = HttpRequest.newBuilder(uri).header("Accept", "application/json")
        if (!anonymous) builder.header("Authorization", "Bearer ${connection.token}")
        if (body != null) builder.header("Content-Type", "application/octet-stream")
        builder.method(method, if (body != null) HttpRequest.BodyPublishers.ofByteArray(body) else HttpRequest.BodyPublishers.noBody())
        if (timeoutMs > 0) builder.timeout(Duration.ofMillis(timeoutMs))
        val response = try {
            http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        } catch (_: ConnectException) {
            throw AppError(AppErrorKind.NOT_RUNNING, "Aktar isn’t running, or its local API is off.")
        } catch (_: HttpTimeoutException) {
            throw AppError(AppErrorKind.FAILED, "Aktar took too long to answer.")
        } catch (error: java.io.IOException) {
            throw AppError(AppErrorKind.FAILED, error.message ?: error.toString())
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AppError(AppErrorKind.FAILED, error.message ?: "Interrupted")
        }
        val text = String(response.body() ?: ByteArray(0), Charsets.UTF_8)
        val payload = try {
            if (text.isEmpty()) emptyMap<String, Any?>() else (Json.parse(text) as? Map<*, *> ?: emptyMap<String, Any?>())
        } catch (_: Json.ParseException) {
            emptyMap<String, Any?>()
        }
        val status = response.statusCode()
        if (status in 200..299) return payload
        val message = payload["error"] as? String ?: "Aktar answered HTTP $status."
        throw AppError(if (status == 401) AppErrorKind.UNAUTHORIZED else AppErrorKind.FAILED, message, status)
    }
}
