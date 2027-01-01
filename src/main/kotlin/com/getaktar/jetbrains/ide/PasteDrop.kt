package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.core.LinkStyle
import com.getaktar.jetbrains.core.Links
import com.intellij.ide.PasteProvider
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FileDropEvent
import com.intellij.openapi.editor.FileDropHandler
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.actions.PasteAction
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import java.awt.Image
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.awt.image.MultiResolutionImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

/** Reading files and images out of a paste or a drop, and writing the links back into the editor. */
object EditorUploads {
    const val UPLOAD_CHOICE = "Upload to your bucket with Aktar"

    /** The regular files in the list, readable now. */
    private fun regularFiles(files: Collection<File>): List<File> = files.filter { it.isFile && it.canRead() }

    private fun pendingFromFiles(files: List<File>): List<PendingFile> = files.map { file ->
        val virtual = LocalFileSystem.getInstance().findFileByIoFile(file)
        PendingFile(file.name, virtual, file.length()) { file.readBytes() }
    }

    /** A copy made inside the IDE (the Project view, an editor): that pastes the way it always did. */
    private fun fromTheIde(transferable: Transferable): Boolean =
        transferable.transferDataFlavors.any { it.representationClass?.name?.startsWith("com.intellij.") == true }

    /**
     * What a paste would upload: files copied in Finder, Explorer or a file
     * manager, or an image (a screenshot). Empty when it's anything else.
     */
    fun pendingFromClipboard(transferable: Transferable?): List<PendingFile> {
        if (transferable == null || fromTheIde(transferable)) return emptyList()
        try {
            if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                val files = (transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>() ?: emptyList()
                val regular = regularFiles(files)
                if (regular.isNotEmpty()) return pendingFromFiles(regular)
            }
            if (transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                // Taken now: the clipboard may hold something else by the time the upload starts. Encoded then:
                // a big screenshot takes long enough to notice, and a paste runs on the UI thread.
                val image = largest(transferable.getTransferData(DataFlavor.imageFlavor) as? Image ?: return emptyList())
                val (width, height) = image.getWidth(null) to image.getHeight(null)
                if (width <= 0 || height <= 0) return emptyList()
                return listOf(PendingFile(Links.pastedName("image.png"), null, width.toLong() * height * 4) { toPng(image, width, height) })
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return emptyList()
    }

    /** Only whether there's something to upload, without reading it. */
    fun hasUploadable(transferable: Transferable?): Boolean {
        if (transferable == null || fromTheIde(transferable)) return false
        return transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) || transferable.isDataFlavorSupported(DataFlavor.imageFlavor)
    }

    /** On a HiDPI screen the clipboard image has several resolutions: the largest is the real one. */
    private fun largest(source: Image): Image =
        if (source is MultiResolutionImage) source.resolutionVariants.maxByOrNull { it.getWidth(null).toLong() * it.getHeight(null) } ?: source else source

    private fun toPng(image: Image, width: Int, height: Int): ByteArray {
        val buffered = if (image is BufferedImage) {
            image
        } else {
            @Suppress("UndesirableClassUsage")
            BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { target ->
                val g = target.createGraphics()
                try {
                    g.drawImage(image, 0, 0, null)
                } finally {
                    g.dispose()
                }
            }
        }
        val out = ByteArrayOutputStream()
        if (!ImageIO.write(buffered, "png", out)) throw IOException("The image couldn’t be read.")
        return out.toByteArray()
    }

    fun linkStyle(project: Project, editor: Editor): LinkStyle {
        val file = FileDocumentManager.getInstance().getFile(editor.document)
        val language = PsiDocumentManager.getInstance(project).getPsiFile(editor.document)?.language?.id
        return Links.linkStyleForFile(file?.name ?: "", language)
    }

    /**
     * Uploads `files` and writes their links where `marker` is (replacing what
     * it covers, the selection a paste replaces). The document is left alone
     * when nothing went up.
     */
    fun uploadInto(project: Project, editor: Editor, marker: RangeMarker, files: List<PendingFile>) {
        val document = editor.document
        val documentFile = FileDocumentManager.getInstance().getFile(document)
        AktarUploads.uploadInBackground(project, files, documentFile) { uploaded ->
            if (uploaded.isEmpty() || project.isDisposed || editor.isDisposed || !marker.isValid) {
                marker.dispose()
                return@uploadInBackground
            }
            val style = linkStyle(project, editor)
            val text = Links.joinLinks(style, uploaded.map { Links.formatLink(style, it.url, it.filename) })
            WriteCommandAction.runWriteCommandAction(project, "Aktar: Insert Links", null, {
                document.replaceString(marker.startOffset, marker.endOffset, text)
                editor.caretModel.moveToOffset(marker.startOffset + text.length)
            })
            marker.dispose()
        }
    }

    /** "Upload with Aktar" or the other choice, at the caret. */
    fun ask(editor: Editor, otherChoice: String, onUpload: () -> Unit, onOther: () -> Unit) {
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(listOf(UPLOAD_CHOICE, otherChoice))
            .setRenderer(textRenderer { it })
            .setItemChosenCallback { if (it == UPLOAD_CHOICE) onUpload() else onOther() }
            .createPopup()
        popup.showInBestPositionFor(editor)
    }
}

/**
 * Paste in an editor: files copied in the system's file manager, or an image
 * (a screenshot), go up to the bucket and their links go in. Depending on the
 * setting, Aktar asks first (the default), always uploads, or leaves the paste
 * to the IDE. Text and copies made inside the IDE paste as before.
 */
class AktarPasteProvider : PasteProvider {
    companion object {
        private val EP_NAME = ExtensionPointName<PasteProvider>("com.intellij.customPasteProvider")
    }

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    private fun transferable(dataContext: DataContext): Transferable? = dataContext.getData(PasteAction.TRANSFERABLE_PROVIDER)?.produce()

    override fun isPastePossible(dataContext: DataContext): Boolean = isPasteEnabled(dataContext)

    override fun isPasteEnabled(dataContext: DataContext): Boolean {
        if (AktarSettings.getInstance().pasteMode == PasteMode.OFF) return false
        val editor = dataContext.getData(CommonDataKeys.EDITOR) ?: return false
        if (dataContext.getData(CommonDataKeys.PROJECT) == null || editor.isViewer || !editor.document.isWritable) return false
        return EditorUploads.hasUploadable(transferable(dataContext))
    }

    override fun performPaste(dataContext: DataContext) {
        val editor = dataContext.getData(CommonDataKeys.EDITOR) ?: return
        val project = dataContext.getData(CommonDataKeys.PROJECT) ?: return
        val transferable = transferable(dataContext)
        val files = EditorUploads.pendingFromClipboard(transferable)
        if (files.isEmpty()) {
            pasteAsUsual(dataContext, editor, project, transferable)
            return
        }
        val selection = editor.selectionModel
        val marker = if (selection.hasSelection()) {
            editor.document.createRangeMarker(selection.selectionStart, selection.selectionEnd)
        } else {
            editor.document.createRangeMarker(editor.caretModel.offset, editor.caretModel.offset)
        }
        marker.isGreedyToRight = false
        if (AktarSettings.getInstance().pasteMode == PasteMode.UPLOAD) {
            EditorUploads.uploadInto(project, editor, marker, files)
            return
        }
        EditorUploads.ask(
            editor,
            "Paste as usual",
            onUpload = { EditorUploads.uploadInto(project, editor, marker, files) },
            onOther = {
                marker.dispose()
                pasteAsUsual(dataContext, editor, project, transferable)
            },
        )
    }

    /**
     * What the paste would have done without Aktar: the next paste provider
     * that takes it (the Markdown plugin's image paste, for one), otherwise
     * the clipboard's text at the caret.
     */
    private fun pasteAsUsual(dataContext: DataContext, editor: Editor, project: Project, transferable: Transferable?) {
        val next = EP_NAME.extensionList.filter { it !is AktarPasteProvider }.firstOrNull {
            try {
                it.isPasteEnabled(dataContext)
            } catch (_: Exception) {
                false
            }
        }
        if (next != null) {
            next.performPaste(dataContext)
            return
        }
        val text = try {
            if (transferable?.isDataFlavorSupported(DataFlavor.stringFlavor) == true) transferable.getTransferData(DataFlavor.stringFlavor) as? String else null
        } catch (_: Exception) {
            null
        } ?: return
        WriteCommandAction.runWriteCommandAction(project, "Paste", null, {
            val selection = editor.selectionModel
            val start = if (selection.hasSelection()) selection.selectionStart else editor.caretModel.offset
            val end = if (selection.hasSelection()) selection.selectionEnd else start
            editor.document.replaceString(start, end, text)
            editor.caretModel.moveToOffset(start + text.length)
            selection.removeSelection()
        })
    }
}

/**
 * Dropping files on an editor: depending on the setting, Aktar asks whether
 * to upload them (the default), always uploads, or leaves the drop to the IDE
 * (which opens them). The links go in at the caret.
 */
class AktarFileDropHandler : FileDropHandler {
    override suspend fun handleDrop(e: FileDropEvent): Boolean {
        val mode = AktarSettings.getInstance().pasteMode
        if (mode == PasteMode.OFF) return false
        val editor = e.editor ?: return false
        if (editor.isViewer || !editor.document.isWritable) return false
        val files = e.files.filter { it.isFile && it.canRead() }
        if (files.isEmpty()) return false
        val project = e.project
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed || editor.isDisposed) return@invokeLater
            val pending = files.map { file -> PendingFile(file.name, LocalFileSystem.getInstance().findFileByIoFile(file), file.length()) { file.readBytes() } }
            val offset = editor.caretModel.offset
            val marker = editor.document.createRangeMarker(offset, offset)
            if (mode == PasteMode.UPLOAD) {
                EditorUploads.uploadInto(project, editor, marker, pending)
            } else {
                EditorUploads.ask(
                    editor,
                    if (files.size == 1) "Open the file" else "Open the files",
                    onUpload = { EditorUploads.uploadInto(project, editor, marker, pending) },
                    onOther = {
                        marker.dispose()
                        for (file in files) {
                            LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file)?.let { OpenFileDescriptor(project, it).navigate(true) }
                        }
                    },
                )
            }
        }
        return true
    }
}
