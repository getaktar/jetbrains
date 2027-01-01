package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.core.Links
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/** The base of every Aktar action: they work while indexing and decide visibility off the UI thread. */
abstract class AktarAction : AnAction(), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT
}

private fun uploadFiles(project: Project?, files: List<VirtualFile>) {
    if (files.any { it.isDirectory }) Notify.warning(project, "Folders can’t be uploaded yet. Select the files inside instead.")
    val pending = files.filter { !it.isDirectory }.map { file -> PendingFile(file.name, file, file.length) { file.contentsToByteArray() } }
    if (pending.isEmpty()) return
    AktarUploads.uploadInBackground(project, pending, null) { AktarUploads.announce(project, it) }
}

/** Project view and editor tab: the selected files go up, and their links are copied. */
class UploadSelectedFilesAction : AktarAction() {
    private fun selected(e: AnActionEvent): List<VirtualFile> = e.getData(CommonDataKeys.VIRTUAL_FILE_ARRAY)?.toList()
        ?: listOfNotNull(e.getData(CommonDataKeys.VIRTUAL_FILE))

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = selected(e).any { !it.isDirectory && it.isInLocalFileSystem }
    }

    override fun actionPerformed(e: AnActionEvent) {
        uploadFiles(e.project, selected(e).filter { it.isInLocalFileSystem })
    }
}

/** Tools > Aktar: files picked in a file chooser. */
class UploadFileAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val descriptor = FileChooserDescriptor(true, false, false, false, false, true).withTitle("Upload with Aktar")
        val picked = FileChooser.chooseFiles(descriptor, e.project, null)
        if (picked.isNotEmpty()) uploadFiles(e.project, picked.toList())
    }
}

/** The selection (or the whole file) as a UTF-8 text file in the bucket; the link is copied. */
class ShareSelectionAction : AktarAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && e.getData(CommonDataKeys.EDITOR) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val project = e.project
        val selections = editor.caretModel.allCarets.filter { it.hasSelection() }.mapNotNull { it.selectedText }
        val text = if (selections.isNotEmpty()) selections.joinToString("\n\n") else editor.document.text
        if (text.isBlank()) {
            Notify.warning(project, "There’s nothing to share.")
            return
        }
        val file = FileDocumentManager.getInstance().getFile(editor.document)
        val name = Links.snippetName(if (file == null || !file.isInLocalFileSystem) file?.name ?: "snippet.txt" else file.path)
        val bytes = text.toByteArray(Charsets.UTF_8)
        AktarUploads.uploadInBackground(project, listOf(PendingFile(name, null, bytes.size.toLong()) { bytes }), file) { AktarUploads.announce(project, it) }
    }
}

class RecentUploadsAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.showRecent(e.project)
}

class ChooseDestinationAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.chooseDestination(e.project)
}

class SetUpAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.setUp(e.project)
}

class ConnectAppAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.connectApp(e.project)
}

class DisconnectAppAction : AktarAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = AppBridge.getInstance().state != BridgeState.Off || AktarSettings.getInstance().all().any { it.fromApp }
    }

    override fun actionPerformed(e: AnActionEvent) = AktarFlows.disconnectApp(e.project)
}

class AddFromTransferAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.addFromTransfer(e.project)
}

class AddManuallyAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.addManually(e.project)
}

class RemoveDestinationAction : AktarAction() {
    override fun actionPerformed(e: AnActionEvent) = AktarFlows.removeDestination(e.project)
}
