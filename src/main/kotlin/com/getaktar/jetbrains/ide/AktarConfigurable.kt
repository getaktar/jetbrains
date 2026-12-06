package com.getaktar.jetbrains.ide

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel

/** Settings > Tools > Aktar. */
class AktarConfigurable : BoundConfigurable("Aktar") {
    private val destinationLabel = JBLabel()
    private val appLabel = JBLabel()

    private fun refreshLabels() {
        val destination = AktarSettings.getInstance().defaultDestination()
        destinationLabel.text = if (destination == null) {
            "No destination yet."
        } else {
            "Uploads go to ${destination.name}${if (destination.fromApp) " (${throughTheApp(destination.appKind, destination.appProvider)})" else ""}."
        }
        appLabel.text = AppBridge.getInstance().describe()
    }

    override fun createPanel(): DialogPanel {
        val settings = AktarSettings.getInstance()
        refreshLabels()
        val pasteMode = ComboBox(PasteMode.entries.toTypedArray()).apply {
            renderer = textRenderer { it.label }
        }
        return panel {
            group("Destination") {
                row { cell(destinationLabel) }
                row {
                    button("Choose…") { AktarFlows.chooseDestination(null) }
                    button("Add…") { AktarFlows.setUp(null) }
                    button("Remove…") { AktarFlows.removeDestination(null) }
                }
            }
            group("Aktar App") {
                row { cell(appLabel) }
                row {
                    button("Connect…") { AktarFlows.connectApp(null) }
                    button("Disconnect") { AktarFlows.disconnectApp(null) }
                }
                row {
                    comment("Uses the destinations of Aktar for Mac, Windows or Linux on this computer. The IDE never sees their keys.")
                }
            }
            group("Uploads") {
                row("Path template:") {
                    textField()
                        .align(AlignX.FILL)
                        .bindText({ settings.pathTemplate }, { settings.pathTemplate = it })
                        .comment(
                            "Where uploads sent with keys on this computer go, for example <code>docs/{workspace}/{year}/{short}.{ext}</code>. " +
                                "Empty uses the destination's own path. Uploads through the Aktar app always use the app's path.<br>" +
                                "Variables: {workspace} {document} {documentFolder} {year} {month} {day} {date} {time} {short} {filename} {ext} {uuid} {random} {sha256}",
                        )
                }
                row {
                    checkBox("Remove the location from photos before they're uploaded")
                        .bindSelected({ settings.removeLocation }, { settings.removeLocation = it })
                }
                row {
                    checkBox("Copy the link after uploading from the Project view or sharing a selection")
                        .bindSelected({ settings.copyLinkAfterUpload }, { settings.copyLinkAfterUpload = it })
                }
                row("Files and images pasted or dropped into an editor:") {
                    cell(pasteMode)
                        .onReset { pasteMode.selectedItem = settings.pasteMode }
                        .onIsModified { pasteMode.selectedItem != settings.pasteMode }
                        .onApply { (pasteMode.selectedItem as? PasteMode)?.let { settings.pasteMode = it } }
                }
            }
        }
    }

    override fun reset() {
        refreshLabels()
        super.reset()
    }
}
