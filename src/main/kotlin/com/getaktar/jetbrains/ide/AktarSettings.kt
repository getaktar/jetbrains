package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.bridge.AppApi
import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ObjectKey
import com.getaktar.jetbrains.core.ProviderPreset
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.messages.Topic
import com.intellij.util.xmlb.annotations.XCollection

/** Told when destinations, the chosen one, the app connection or settings change. */
fun interface AktarListener {
    fun changed()

    companion object {
        @JvmField
        @Topic.AppLevel
        val TOPIC: Topic<AktarListener> = Topic(AktarListener::class.java, Topic.BroadcastDirection.NONE)

        fun publish() {
            ApplicationManager.getApplication().messageBus.syncPublisher(TOPIC).changed()
        }
    }
}

/** What happens when files or an image are pasted or dropped into an editor. */
enum class PasteMode(val label: String) {
    ASK("Ask each time"),
    UPLOAD("Upload with Aktar"),
    OFF("Leave to the IDE"),
}

/** A destination as it's stored (no keys: those are in the password safe). */
class DestinationBean {
    var id: String = ""
    var name: String = ""
    var preset: String = ProviderPreset.CUSTOM_S3.id
    var accountID: String? = null
    var endpoint: String = ""
    var region: String = "auto"
    var bucket: String = ""
    var publicBaseURL: String = ""
    var objectPathTemplate: String = ObjectKey.DEFAULT_KEY_TEMPLATE
    var forcePathStyle: Boolean = false
    var shortCache: Boolean? = null
    var isPrivate: Boolean = false
    var fromApp: Boolean = false
    var appKind: String? = null
    var appProvider: String? = null
    var appKeyLinks: Boolean = true

    fun toConfig(): DestinationConfig? {
        val providerPreset = ProviderPreset.fromId(preset) ?: return null
        if (id.isEmpty()) return null
        return DestinationConfig(
            id = id,
            name = name,
            preset = providerPreset,
            accountID = accountID,
            endpoint = endpoint,
            region = region,
            bucket = bucket,
            publicBaseURL = publicBaseURL,
            objectPathTemplate = objectPathTemplate,
            forcePathStyle = forcePathStyle,
            shortCache = shortCache,
            isPrivate = isPrivate,
            fromApp = fromApp,
            appKind = appKind,
            appProvider = appProvider,
            appKeyLinks = appKeyLinks,
        )
    }

    companion object {
        fun from(config: DestinationConfig) = DestinationBean().apply {
            id = config.id
            name = config.name
            preset = config.preset.id
            accountID = config.accountID
            endpoint = config.endpoint
            region = config.region
            bucket = config.bucket
            publicBaseURL = config.publicBaseURL
            objectPathTemplate = config.objectPathTemplate
            forcePathStyle = config.forcePathStyle
            shortCache = config.shortCache
            isPrivate = config.isPrivate
            fromApp = config.fromApp
            appKind = config.appKind
            appProvider = config.appProvider
            appKeyLinks = config.appKeyLinks
        }
    }
}

class RecentUploadBean {
    var url: String = ""
    var filename: String = ""
    var destination: String = ""
    var at: Long = 0
}

/**
 * The plugin's settings and destinations, kept in `aktar.xml` on this
 * computer only (not roamed by Settings Sync). Storage keys and the app token
 * are never here: they're in the IDE's password safe (see [AktarSecrets]).
 */
@Service(Service.Level.APP)
@State(name = "AktarSettings", storages = [Storage(value = "aktar.xml", roamingType = RoamingType.DISABLED)])
class AktarSettings : PersistentStateComponent<AktarSettings.SettingsState> {
    class SettingsState {
        @get:XCollection(style = XCollection.Style.v2)
        var destinations: MutableList<DestinationBean> = ArrayList()
        var defaultDestinationId: String? = null

        @get:XCollection(style = XCollection.Style.v2)
        var recent: MutableList<RecentUploadBean> = ArrayList()
        var appPort: Int = AppApi.DEFAULT_PORT
        var pathTemplate: String = ""
        var removeLocation: Boolean = true
        var copyLinkAfterUpload: Boolean = true
        var pasteMode: String = PasteMode.ASK.name
    }

    private var state = SettingsState()

    companion object {
        const val RECENT_LIMIT = 30

        fun getInstance(): AktarSettings = service()
    }

    @Synchronized
    override fun getState(): SettingsState = state

    @Synchronized
    override fun loadState(loaded: SettingsState) {
        state = loaded
    }

    // Destinations

    @Synchronized
    fun all(): List<DestinationConfig> = state.destinations.mapNotNull { it.toConfig() }

    fun find(id: String): DestinationConfig? = all().firstOrNull { it.id.equals(id, ignoreCase = true) }

    @Synchronized
    fun defaultDestination(): DestinationConfig? {
        val all = all()
        return all.firstOrNull { it.id == state.defaultDestinationId } ?: all.firstOrNull()
    }

    fun setDefault(id: String) {
        synchronized(this) { state.defaultDestinationId = id }
        AktarListener.publish()
    }

    fun save(destinations: List<DestinationConfig>) {
        synchronized(this) { state.destinations = destinations.map { DestinationBean.from(it) }.toMutableList() }
        AktarListener.publish()
    }

    /** Adds or replaces (by ID) a destination. */
    fun upsert(destination: DestinationConfig) {
        synchronized(this) {
            val others = all().filter { !it.id.equals(destination.id, ignoreCase = true) }
            state.destinations = (others + destination).map { DestinationBean.from(it) }.toMutableList()
        }
        AktarListener.publish()
    }

    fun remove(id: String) {
        save(all().filter { !it.id.equals(id, ignoreCase = true) })
    }

    // Recent uploads

    @Synchronized
    fun recent(): List<RecentUploadBean> = state.recent.filter { it.url.isNotEmpty() }

    fun remember(url: String, filename: String, destination: String) {
        synchronized(this) {
            val list = state.recent.filter { it.url != url }.toMutableList()
            list.add(0, RecentUploadBean().also {
                it.url = url
                it.filename = filename
                it.destination = destination
                it.at = System.currentTimeMillis()
            })
            state.recent = list.take(RECENT_LIMIT).toMutableList()
        }
    }

    // Options

    var appPort: Int
        @Synchronized get() = state.appPort.takeIf { it in 1..65535 } ?: AppApi.DEFAULT_PORT
        @Synchronized set(value) {
            state.appPort = value
        }

    var pathTemplate: String
        @Synchronized get() = state.pathTemplate
        set(value) {
            synchronized(this) { state.pathTemplate = value }
            AktarListener.publish()
        }

    var removeLocation: Boolean
        @Synchronized get() = state.removeLocation
        @Synchronized set(value) {
            state.removeLocation = value
        }

    var copyLinkAfterUpload: Boolean
        @Synchronized get() = state.copyLinkAfterUpload
        @Synchronized set(value) {
            state.copyLinkAfterUpload = value
        }

    var pasteMode: PasteMode
        @Synchronized get() = PasteMode.entries.firstOrNull { it.name == state.pasteMode } ?: PasteMode.ASK
        @Synchronized set(value) {
            state.pasteMode = value.name
        }
}
