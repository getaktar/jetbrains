package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.bridge.AppApi
import com.getaktar.jetbrains.core.ConnectionResult
import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.PublicLinkCheck
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.Transfer
import com.getaktar.jetbrains.core.errorMessage
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.InputValidatorEx
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import java.awt.datatransfer.DataFlavor

/** The interactive parts: setting up destinations, choosing one, recent uploads. Call these on the UI thread. */
object AktarFlows {
    private class Choice(val label: String, val detail: String? = null, val run: () -> Unit)

    private fun choose(project: Project?, title: String, choices: List<Choice>) {
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(choices)
            .setTitle(title)
            .setRenderer(textRenderer { c -> if (c.detail != null) "${c.label}  (${c.detail})" else c.label })
            .setItemChosenCallback { it.run() }
            .createPopup()
        show(project, popup)
    }

    fun show(project: Project?, popup: JBPopup) {
        if (project != null && !project.isDisposed) popup.showCenteredInCurrentWindow(project) else popup.showInFocusCenter()
    }

    /** Runs blocking work under a modal progress dialog, then `onDone` on the UI thread. */
    private fun <T> withProgress(project: Project?, title: String, work: () -> T, onDone: (Result<T>) -> Unit) {
        object : Task.Modal(project, title, false) {
            private var result: Result<T>? = null

            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                result = try {
                    Result.success(work())
                } catch (error: Exception) {
                    Result.failure(error)
                }
            }

            override fun onFinished() {
                result?.let(onDone)
            }
        }.queue()
    }

    // Setting up

    fun setUp(project: Project?) {
        choose(
            project,
            "Where should uploads go?",
            listOf(
                Choice("Connect to the Aktar App", "the IDE never sees the keys") { connectApp(project) },
                Choice("Add from a Transfer Link", "from Share in Aktar on any device") { addFromTransfer(project) },
                Choice("Add Manually", "endpoint, bucket, public URL and keys") { addManually(project) },
            ),
        )
    }

    fun connectApp(project: Project?) {
        val bridge = AppBridge.getInstance()
        val cli = bridge.cliConnection()
        var token: String? = null
        var port = AppApi.DEFAULT_PORT
        if (cli != null) {
            val answer = Messages.showDialog(
                project,
                "The Aktar CLI on this computer is already connected to the app. Use the same connection?",
                "Connect to the Aktar App",
                arrayOf("Use It", "Paste a Token", Messages.getCancelButton()),
                0,
                Messages.getQuestionIcon(),
            )
            if (answer == 2 || answer < 0) return
            if (answer == 0) {
                token = cli.token
                port = cli.port
            }
        }
        if (token == null) {
            token = Messages.showPasswordDialog(
                project,
                "In Aktar, open Settings > Integrations, turn on Allow local connections and copy the token.",
                "Connect to the Aktar App",
                null,
                object : InputValidatorEx {
                    override fun getErrorText(inputString: String): String? =
                        if (inputString.isBlank() || AppApi.isAppToken(inputString)) null else "That doesn’t look like an Aktar token."

                    override fun checkInput(inputString: String): Boolean = AppApi.isAppToken(inputString)

                    override fun canClose(inputString: String): Boolean = checkInput(inputString)
                },
            )
            if (token.isNullOrBlank()) return
        }
        val chosenToken = token
        val chosenPort = port
        withProgress(project, "Connecting to Aktar…", { bridge.save(chosenToken, chosenPort) }) { result ->
            val state = result.getOrNull()
            if (state is BridgeState.Connected) {
                val count = state.destinations.size
                Notify.info(
                    project,
                    if (count == 1) "Connected to Aktar ${state.version}. 1 destination is ready."
                    else "Connected to Aktar ${state.version}. $count destinations are ready.",
                )
            } else {
                Notify.error(project, "Couldn’t connect to Aktar: ${result.exceptionOrNull()?.let { errorMessage(it) } ?: bridge.describe()}")
            }
        }
    }

    fun disconnectApp(project: Project?) {
        withProgress(project, "Disconnecting from Aktar…", { AppBridge.getInstance().disconnect() }) {
            Notify.info(project, "Disconnected from the Aktar app.")
        }
    }

    private fun clipboardText(): String = try {
        (CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor) ?: "").trim()
    } catch (_: Exception) {
        ""
    }

    fun addFromTransfer(project: Project?) {
        val clipboard = clipboardText()
        val link = Messages.showInputDialog(
            project,
            "In Aktar on your Mac, PC or phone, open the destination, choose Share and copy the transfer link (aktar://import#…).",
            "Add from a Transfer Link",
            null,
            if (Transfer.looksLikeTransferLink(clipboard)) clipboard else "",
            object : InputValidatorEx {
                override fun getErrorText(inputString: String): String? {
                    if (inputString.isBlank()) return null
                    return try {
                        Transfer.parseTransferLink(inputString)
                        null
                    } catch (error: Transfer.TransferError) {
                        error.message
                    }
                }

                override fun checkInput(inputString: String): Boolean = inputString.isNotBlank() && getErrorText(inputString) == null

                override fun canClose(inputString: String): Boolean = checkInput(inputString)
            },
        )
        if (link.isNullOrBlank()) return
        val code = Messages.showInputDialog(
            project,
            "Type the 12-character code shown next to the link (XXXX-XXXX-XXXX).",
            "Add from a Transfer Link",
            null,
            "",
            object : InputValidatorEx {
                override fun getErrorText(inputString: String): String? =
                    if (inputString.isEmpty() || Transfer.formatTransferCodeInput(inputString).replace("-", "").length == 12) null else "The code has 12 characters."

                override fun checkInput(inputString: String): Boolean = Transfer.formatTransferCodeInput(inputString).replace("-", "").length == 12

                override fun canClose(inputString: String): Boolean = checkInput(inputString)
            },
        )
        if (code.isNullOrEmpty()) return
        withProgress(project, "Opening the transfer link…", {
            val payload = Transfer.openTransfer(link, code)
            val settings = AktarSettings.getInstance()
            val existing = settings.find(payload.destination.id)
            settings.upsert(payload.destination.copy(fromApp = existing?.fromApp ?: false))
            AktarSecrets.setCredentials(payload.destination.id, payload.credentials)
            settings.setDefault(payload.destination.id)
            payload.destination
        }) { result ->
            result.fold(
                { Notify.info(project, "“${it.name}” is added, and uploads go there now.") },
                { Notify.error(project, errorMessage(it)) },
            )
        }
    }

    fun addManually(project: Project?) {
        val dialog = ManualDestinationDialog(project)
        if (!dialog.showAndGet()) return
        val destination = dialog.destination()
        val credentials = dialog.credentials()
        withProgress<ConnectionResult>(project, "Checking the bucket…", { AktarUploads.test(destination, credentials) }) { result ->
            val check = result.getOrElse {
                Notify.error(project, errorMessage(it))
                return@withProgress
            }
            if (!check.writable) {
                Notify.error(project, "Connected, but this key cannot upload files.")
                return@withProgress
            }
            val link = check.publicLink
            if (link != null && link !is PublicLinkCheck.Reachable) {
                val answer = Messages.showOkCancelDialog(
                    project,
                    "Uploads work, but a test file couldn’t be opened from the public URL. Links may not open for others.",
                    "Add a Destination",
                    "Add Anyway",
                    Messages.getCancelButton(),
                    Messages.getWarningIcon(),
                )
                if (answer != Messages.OK) return@withProgress
            }
            save(project, destination, credentials)
        }
    }

    private fun save(project: Project?, destination: DestinationConfig, credentials: StorageCredentials) {
        withProgress(project, "Saving the destination…", {
            val settings = AktarSettings.getInstance()
            settings.upsert(destination)
            AktarSecrets.setCredentials(destination.id, credentials)
            settings.setDefault(destination.id)
        }) { result ->
            result.fold(
                { Notify.info(project, "“${destination.name}” is added, and uploads go there now.") },
                { Notify.error(project, errorMessage(it)) },
            )
        }
    }

    // Choosing and removing

    private fun describe(destination: DestinationConfig): String =
        if (destination.fromApp) throughTheApp(destination.appKind, destination.appProvider) else destination.preset.displayName

    fun chooseDestination(project: Project?) {
        val bridge = AppBridge.getInstance()
        object : Task.Backgroundable(project, "Aktar: checking destinations", true) {
            override fun run(indicator: ProgressIndicator) {
                if (bridge.configured()) bridge.refresh()
            }

            override fun onFinished() {
                showDestinationPicker(project)
            }
        }.queue()
    }

    private fun showDestinationPicker(project: Project?) {
        val settings = AktarSettings.getInstance()
        val current = settings.defaultDestination()
        val items: List<DestinationConfig?> = settings.all() + listOf(null)
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(items)
            .setTitle("Uploads go to…")
            .setRenderer(
                textRenderer<DestinationConfig?>(
                    icon = { value -> if (value == null) AllIcons.General.Add else if (value.id == current?.id) AllIcons.Actions.Checked else null },
                    tooltip = { it?.publicBaseURL?.ifEmpty { null } },
                ) { value -> if (value == null) "Add a Destination…" else "${value.name}  (${describe(value)})" },
            )
            .setItemChosenCallback { value ->
                if (value == null) setUp(project) else settings.setDefault(value.id)
            }
            .createPopup()
        show(project, popup)
    }

    fun removeDestination(project: Project?) {
        val settings = AktarSettings.getInstance()
        val all = settings.all()
        if (all.isEmpty()) {
            Notify.info(project, "Aktar has no destinations to remove.")
            return
        }
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(all)
            .setTitle("Remove which destination from the IDE?")
            .setRenderer(textRenderer { "${it.name}  (${describe(it)})" })
            .setItemChosenCallback { destination ->
                val answer = Messages.showOkCancelDialog(
                    project,
                    "Remove “${destination.name}” from the IDE? Its keys are deleted from this computer. Nothing in the bucket changes.",
                    "Remove a Destination",
                    "Remove",
                    Messages.getCancelButton(),
                    Messages.getWarningIcon(),
                )
                if (answer == Messages.OK) {
                    withProgress(project, "Removing the destination…", {
                        settings.remove(destination.id)
                        AktarSecrets.removeCredentials(destination.id)
                    }) {}
                }
            }
            .createPopup()
        show(project, popup)
    }

    // Recent uploads

    fun showRecent(project: Project?) {
        val recent = AktarSettings.getInstance().recent()
        if (recent.isEmpty()) {
            Notify.info(project, "Nothing uploaded from the IDE yet.")
            return
        }
        val popup = JBPopupFactory.getInstance()
            .createPopupChooserBuilder(recent)
            .setTitle("Copy a link")
            .setRenderer(textRenderer { "${it.filename}  (${it.destination})  ${it.url}" })
            .setNamerForFiltering { "${it.filename} ${it.url}" }
            .setItemChosenCallback {
                Notify.copy(it.url)
                Notify.info(project, "The link is on the clipboard.")
            }
            .createPopup()
        show(project, popup)
    }

    fun onUiThread(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run)
}
