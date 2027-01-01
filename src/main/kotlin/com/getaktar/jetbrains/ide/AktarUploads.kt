package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.bridge.AppError
import com.getaktar.jetbrains.bridge.AppErrorKind
import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ObjectKey
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.StorageError
import com.getaktar.jetbrains.core.StorageErrorKind
import com.getaktar.jetbrains.core.WorkspaceContext
import com.getaktar.jetbrains.core.errorMessage
import com.getaktar.jetbrains.s3.JavaHttpTransport
import com.getaktar.jetbrains.s3.S3Client
import com.getaktar.jetbrains.upload.PoolItem
import com.getaktar.jetbrains.upload.UploadPool
import com.getaktar.jetbrains.upload.UploadRequest
import com.getaktar.jetbrains.upload.Uploader
import com.intellij.ide.BrowserUtil
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Computable
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.datatransfer.StringSelection
import java.util.concurrent.atomic.AtomicInteger

/** A file waiting to go up: its bytes are read when it's its turn. `size` is about how much memory they take. */
class PendingFile(val name: String, val file: VirtualFile? = null, val size: Long, val read: () -> ByteArray)

data class UploadedFile(
    val url: String,
    val key: String,
    /** The name it went up as. */
    val filename: String,
    val destination: DestinationConfig,
    /** Went through the Aktar app (it named the file and kept it in its history). */
    val viaApp: Boolean,
)

object Notify {
    private const val GROUP = "Aktar"

    fun info(project: Project?, message: String, vararg actions: NotificationAction) = show(project, message, NotificationType.INFORMATION, *actions)

    fun warning(project: Project?, message: String, vararg actions: NotificationAction) = show(project, message, NotificationType.WARNING, *actions)

    fun error(project: Project?, message: String, vararg actions: NotificationAction) = show(project, message, NotificationType.ERROR, *actions)

    private fun show(project: Project?, message: String, type: NotificationType, vararg actions: NotificationAction) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(GROUP).createNotification("Aktar", StringUtil.escapeXmlEntities(message), type)
        actions.forEach { notification.addAction(it) }
        notification.notify(project)
    }

    fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))
}

/**
 * Sends files to the chosen destination: through the Aktar app when it's
 * running and has the destination, otherwise straight to the bucket with the
 * keys on this computer.
 */
object AktarUploads {
    private val http by lazy { JavaHttpTransport() }
    private val LAST_EXTENSION = Regex("\\.[^.]+\\z")

    /** What the {workspace}, {document} and {documentFolder} variables are for `file`. */
    fun workspaceContext(project: Project?, file: VirtualFile?): WorkspaceContext {
        if (project == null || project.isDisposed) return WorkspaceContext()
        return ApplicationManager.getApplication().runReadAction(Computable {
            if (file == null) return@Computable WorkspaceContext(workspace = project.name)
            val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file)
            val documentFolder = if (root != null && file.parent != null) VfsUtilCore.getRelativePath(file.parent, root, '/') ?: "" else ""
            WorkspaceContext(
                workspace = root?.name ?: project.name,
                document = file.name.replace(LAST_EXTENSION, ""),
                documentFolder = documentFolder,
            )
        })
    }

    /** The destination to upload to, after checking with the app when it's connected; null when there's none. Blocks. */
    fun destination(): DestinationConfig? {
        val bridge = AppBridge.getInstance()
        if (bridge.configured()) bridge.ensureFresh()
        return AktarSettings.getInstance().defaultDestination()
    }

    /** One file to `destination`. Blocks. */
    fun upload(data: ByteArray, filename: String, destination: DestinationConfig, workspace: WorkspaceContext): UploadedFile {
        val bridge = AppBridge.getInstance()
        if (destination.fromApp || bridge.state != BridgeState.Off) bridge.ensureFresh()
        if (bridge.knows(destination.id)) {
            try {
                val upload = bridge.upload(destination.id, filename, data)
                return UploadedFile(upload.url, upload.objectKey, upload.filename.ifEmpty { filename }, destination, viaApp = true)
            } catch (error: AppError) {
                // Only fall back to the keys here when the app is gone, never after it refused.
                if (error.kind != AppErrorKind.NOT_RUNNING) throw error
            }
        }
        // Keys here only ever reach an S3 bucket, whose links are made from
        // the key. A destination the app says can't have such links (or that
        // isn't S3) goes through the app or not at all.
        if (destination.fromApp && (destination.appKind != null || !destination.appKeyLinks)) {
            throw StorageError(StorageErrorKind.Unknown("“${destination.name}” is used through the Aktar app. Open Aktar and try again."))
        }
        val credentials = AktarSecrets.credentials(destination.id)
            ?: if (destination.fromApp) {
                throw StorageError(StorageErrorKind.Unknown("“${destination.name}” is used through the Aktar app. Open Aktar and try again."))
            } else {
                throw StorageError(StorageErrorKind.CredentialsMissing(destination.name))
            }
        return direct(data, filename, destination, credentials, workspace)
    }

    private fun direct(data: ByteArray, filename: String, destination: DestinationConfig, credentials: StorageCredentials, workspace: WorkspaceContext): UploadedFile {
        val settings = AktarSettings.getInstance()
        val client = S3Client(destination, credentials, http)
        val outcome = Uploader.uploadFile(
            UploadRequest(
                data = data,
                filename = filename,
                destination = destination,
                client = client,
                template = settings.pathTemplate.trim().ifEmpty { destination.objectPathTemplate.ifEmpty { ObjectKey.DEFAULT_KEY_TEMPLATE } },
                workspace = workspace,
                removeLocation = settings.removeLocation,
            ),
        )
        return UploadedFile(outcome.url, outcome.key, outcome.filename, destination, viaApp = false)
    }

    /** Checks a destination with keys here: can it list, write, and be read from its public URL? Blocks. */
    fun test(destination: DestinationConfig, credentials: StorageCredentials) = S3Client(destination, credentials, http).testConnection()

    /**
     * Uploads files, a few at a time, in a cancellable background task, then
     * hands what went up (in the files' order) to `onDone` on the UI thread. `onDone`
     * isn't called when nothing could start.
     */
    fun uploadInBackground(project: Project?, files: List<PendingFile>, contextFile: VirtualFile?, onDone: (List<UploadedFile>) -> Unit) {
        if (files.isEmpty()) return
        val title = if (files.size == 1) "Aktar: uploading ${files[0].name}" else "Aktar: uploading ${files.size} files"
        object : Task.Backgroundable(project, title, true) {
            private var done: List<UploadedFile> = emptyList()
            private var started = false

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = files.size == 1
                val destination = destination()
                if (destination == null) {
                    ApplicationManager.getApplication().invokeLater {
                        Notify.warning(project, "Aktar has no destination to upload to yet.", NotificationAction.createSimpleExpiring("Set Up Aktar") { AktarFlows.setUp(project) })
                    }
                    return
                }
                started = true
                val workspace = workspaceContext(project, contextFile ?: files.firstOrNull()?.file)
                val uploaded = arrayOfNulls<UploadedFile>(files.size)
                val finished = AtomicInteger()
                val send = { index: Int ->
                    val file = files[index]
                    if (files.size > 1) indicator.text2 = "${index + 1}/${files.size} ${file.name}"
                    try {
                        uploaded[index] = upload(file.read(), file.name, destination, workspace)
                    } catch (error: Exception) {
                        val message = "Couldn’t upload ${file.name}: ${errorMessage(error)}"
                        ApplicationManager.getApplication().invokeLater { Notify.error(project, message) }
                    }
                    if (files.size > 1) indicator.fraction = finished.incrementAndGet().toDouble() / files.size
                }
                try {
                    UploadPool.run(files.map { PoolItem(it.name, it.size) }, AppExecutorUtil.getAppExecutorService(), { indicator.isCanceled }, send)
                } finally {
                    done = uploaded.filterNotNull()
                    done.forEach { AktarSettings.getInstance().remember(it.url, it.filename, it.destination.name) }
                }
            }

            override fun onSuccess() {
                if (started) onDone(done)
            }
        }.queue()
    }

    /** Copies the links (one per line) and says so, with a way to open the first. */
    fun announce(project: Project?, uploaded: List<UploadedFile>) {
        if (uploaded.isEmpty()) return
        val copy = AktarSettings.getInstance().copyLinkAfterUpload
        val links = uploaded.joinToString("\n") { it.url }
        if (copy) Notify.copy(links)
        val message = if (uploaded.size == 1) {
            if (copy) "${uploaded[0].filename} is uploaded. The link is on the clipboard." else "${uploaded[0].filename} is uploaded."
        } else {
            if (copy) "${uploaded.size} files are uploaded. The links are on the clipboard." else "${uploaded.size} files are uploaded."
        }
        val open = NotificationAction.createSimple("Open") { BrowserUtil.browse(uploaded[0].url) }
        if (copy) Notify.info(project, message, open) else Notify.info(project, message, open, NotificationAction.createSimpleExpiring("Copy Link") { Notify.copy(links) })
    }
}
