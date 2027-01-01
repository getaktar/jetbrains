package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.bridge.AppApi
import com.getaktar.jetbrains.bridge.AppClient
import com.getaktar.jetbrains.bridge.AppConnection
import com.getaktar.jetbrains.bridge.AppDestination
import com.getaktar.jetbrains.bridge.AppError
import com.getaktar.jetbrains.bridge.AppErrorKind
import com.getaktar.jetbrains.bridge.AppUpload
import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ObjectKey
import com.getaktar.jetbrains.core.ProviderPreset
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service

/**
 * What an app destination that isn't S3 is called, or null for S3. The
 * preset or upload provider names it first ("nextcloud" is a WebDAV kind,
 * "ftps" an FTP one, "imgur" a Custom Uploader), then the kind. A kind this
 * version doesn't know yet is "Aktar destination".
 */
fun appKindName(kind: String?, provider: String? = null): String? {
    when (provider) {
        "nextcloud" -> return "Nextcloud"
        "ftps" -> return "FTPS"
        "localFolder" -> return "Local Folder"
        "imgur" -> return "Imgur"
    }
    return when (kind) {
        null, "", "s3" -> null
        "http" -> "Custom Uploader"
        "webdav" -> "WebDAV"
        "sftp" -> "SFTP"
        "ftp" -> "FTP"
        "scp" -> "SCP"
        "github" -> "GitHub"
        "immich" -> "Immich"
        "pcloud" -> "pCloud"
        "local" -> "Local Folder"
        else -> "Aktar destination"
    }
}

/** "through the Aktar app", with what the destination is when it isn't S3. */
fun throughTheApp(kind: String?, provider: String? = null): String =
    appKindName(kind, provider)?.let { "$it, through the Aktar app" } ?: "through the Aktar app"

sealed class BridgeState {
    object Off : BridgeState()
    object Checking : BridgeState()
    data class Connected(val version: String, val destinations: List<AppDestination>) : BridgeState()
    object NotRunning : BridgeState()
    data class Failed(val message: String) : BridgeState()
}

/**
 * The connection to the Aktar app on this computer (Mac 0.18.0 / Windows
 * 0.11.0 / Linux 0.15.0 and later), through its local API on 127.0.0.1.
 * When it's there, its destinations are used through it: the IDE never sees
 * the storage keys, and uploads show up in Aktar's history and run its hooks.
 *
 * Every method that talks to the app or the password safe blocks: call it
 * off the UI thread.
 */
@Service(Service.Level.APP)
class AppBridge {
    @Volatile
    var state: BridgeState = BridgeState.Off
        private set

    private var client: AppClient? = null
    @Volatile
    private var checkedAt = 0L
    private val freshLock = Any()

    companion object {
        /** A check younger than this is trusted before an upload. */
        private const val FRESH_MS = 30_000L

        fun getInstance(): AppBridge = service()
    }

    private fun set(next: BridgeState) {
        val changed = next != state
        state = next
        if (changed) AktarListener.publish()
    }

    fun configured(): Boolean = AktarSecrets.appToken() != null

    /** The connection `aktar login` saved for the CLI, if there is one. */
    fun cliConnection(): AppConnection? = AppApi.readCliConnection()

    /** Saves a connection and checks it. */
    fun save(token: String, port: Int = AppApi.DEFAULT_PORT): BridgeState {
        AktarSecrets.setAppToken(token.trim())
        AktarSettings.getInstance().appPort = port
        synchronized(this) { client = null }
        return refresh()
    }

    fun disconnect() {
        AktarSecrets.setAppToken(null)
        synchronized(this) { client = null }
        set(BridgeState.Off)
        // The app's destinations can't be used without it.
        val settings = AktarSettings.getInstance()
        settings.save(settings.all().filter { !it.fromApp })
    }

    /** Checks again unless a check just succeeded. One check for all the uploads that ask at the same time. */
    fun ensureFresh(): BridgeState = synchronized(freshLock) {
        val current = state
        if (current is BridgeState.Connected && System.currentTimeMillis() - checkedAt < FRESH_MS) current else refresh()
    }

    fun refresh(): BridgeState {
        val token = AktarSecrets.appToken()
        if (token == null) {
            synchronized(this) { client = null }
            set(BridgeState.Off)
            return state
        }
        val port = AktarSettings.getInstance().appPort
        val current = synchronized(this) {
            val existing = client
            if (existing == null || existing.connection.token != token || existing.connection.port != port) {
                AppClient(AppConnection(port, token)).also { client = it }
            } else {
                existing
            }
        }
        if (state !is BridgeState.Connected) set(BridgeState.Checking)
        try {
            val status = current.status()
            val destinations = current.destinations()
            checkedAt = System.currentTimeMillis()
            set(BridgeState.Connected(status.version, destinations))
            adopt(destinations, status.defaultDestinationId)
        } catch (error: AppError) {
            if (error.kind == AppErrorKind.NOT_RUNNING) set(BridgeState.NotRunning) else set(BridgeState.Failed(error.message ?: error.toString()))
        } catch (error: Exception) {
            set(BridgeState.Failed(error.message ?: error.toString()))
        }
        return state
    }

    /**
     * The app's destinations become the plugin's, under the same IDs a
     * transfer code would give, so the same bucket is one destination whether
     * it's used through the app or with keys on this computer.
     */
    private fun adopt(destinations: List<AppDestination>, defaultId: String?) {
        val settings = AktarSettings.getInstance()
        val current = settings.all().toMutableList()
        var changed = false
        for (app in destinations) {
            val id = app.id.uppercase()
            val index = current.indexOfFirst { it.id.uppercase() == id }
            val appKind = app.kind.takeIf { it != "s3" }
            val appProvider = if (appKind == null) null else (app.uploadProvider ?: app.provider.ifEmpty { null })
            val appKeyLinks = app.effectiveCapabilities.keyLinks
            if (index >= 0) {
                val existing = current[index]
                if (existing.name != app.name || existing.bucket != app.bucket || existing.publicBaseURL != app.publicBaseURL || !existing.fromApp ||
                    existing.appKind != appKind || existing.appProvider != appProvider || existing.appKeyLinks != appKeyLinks
                ) {
                    current[index] = existing.copy(
                        name = app.name,
                        bucket = app.bucket,
                        publicBaseURL = app.publicBaseURL,
                        fromApp = true,
                        appKind = appKind,
                        appProvider = appProvider,
                        appKeyLinks = appKeyLinks,
                    )
                    changed = true
                }
                continue
            }
            val preset = ProviderPreset.fromId(app.provider) ?: ProviderPreset.CUSTOM_S3
            current.add(
                DestinationConfig(
                    id = id,
                    name = app.name,
                    preset = preset,
                    endpoint = "",
                    region = "auto",
                    bucket = app.bucket,
                    publicBaseURL = app.publicBaseURL,
                    objectPathTemplate = ObjectKey.DEFAULT_KEY_TEMPLATE,
                    forcePathStyle = false,
                    fromApp = true,
                    appKind = appKind,
                    appProvider = appProvider,
                    appKeyLinks = appKeyLinks,
                ),
            )
            changed = true
        }
        // Gone from the app and without keys here: nothing could upload to it.
        val appIds = destinations.map { it.id.uppercase() }.toSet()
        val kept = ArrayList<DestinationConfig>()
        for (destination in current) {
            if (destination.fromApp && destination.id.uppercase() !in appIds && AktarSecrets.credentials(destination.id) == null) {
                changed = true
                continue
            }
            kept.add(destination)
        }
        if (changed) settings.save(kept)
        val chosen = settings.defaultDestination()
        if (chosen == null || (changed && kept.all { it.fromApp } && defaultId != null)) {
            val preferred = defaultId?.uppercase()
            val next = kept.firstOrNull { it.id.uppercase() == preferred } ?: kept.firstOrNull()
            if (next != null && next.id != chosen?.id) settings.setDefault(next.id)
        }
    }

    /** The app is connected and has this destination. */
    fun knows(destinationId: String): Boolean {
        val current = state
        return current is BridgeState.Connected && current.destinations.any { it.id.equals(destinationId, ignoreCase = true) }
    }

    fun upload(destinationId: String, filename: String, data: ByteArray): AppUpload {
        val current = state
        val appClient = synchronized(this) { client }
        if (appClient == null || current !is BridgeState.Connected) throw AppError(AppErrorKind.NOT_RUNNING, "Aktar isn’t running, or its local API is off.")
        val app = current.destinations.firstOrNull { it.id.equals(destinationId, ignoreCase = true) }
        return appClient.upload(app?.id ?: destinationId, filename, data)
    }

    fun describe(): String = when (val current = state) {
        BridgeState.Off -> "Not connected."
        BridgeState.Checking -> "Checking…"
        is BridgeState.Connected -> "Connected to Aktar ${current.version}."
        BridgeState.NotRunning -> "Aktar isn’t running, or its local API is off."
        is BridgeState.Failed -> current.message
    }
}
