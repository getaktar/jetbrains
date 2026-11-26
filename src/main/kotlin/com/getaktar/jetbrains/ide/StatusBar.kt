package com.getaktar.jetbrains.ide

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import java.awt.Component
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean

/** Where uploads go, in the status bar; a click chooses another destination. */
class AktarStatusBarWidgetFactory : StatusBarWidgetFactory {
    companion object {
        const val ID = "AktarDestination"
        private val firstCheck = AtomicBoolean(false)
    }

    override fun getId(): String = ID

    override fun getDisplayName(): String = "Aktar Destination"

    override fun isAvailable(project: Project): Boolean = true

    override fun createWidget(project: Project): StatusBarWidget {
        // The app's destinations, and whether it's running, without waiting for the first upload.
        if (firstCheck.compareAndSet(false, true)) {
            ApplicationManager.getApplication().executeOnPooledThread { AppBridge.getInstance().refresh() }
        }
        return AktarStatusBarWidget(project)
    }
}

class AktarStatusBarWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.TextPresentation {
    private var statusBar: StatusBar? = null

    override fun ID(): String = AktarStatusBarWidgetFactory.ID

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        ApplicationManager.getApplication().messageBus.connect(this).subscribe(
            AktarListener.TOPIC,
            AktarListener {
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) this.statusBar?.updateWidget(ID())
                }
            },
        )
    }

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun getText(): String {
        val destination = AktarSettings.getInstance().defaultDestination() ?: return "Aktar"
        val state = AppBridge.getInstance().state
        val waiting = destination.fromApp && state !is BridgeState.Connected && state != BridgeState.Checking
        return if (waiting) "Aktar: ${destination.name} (app not connected)" else "Aktar: ${destination.name}"
    }

    override fun getAlignment(): Float = Component.CENTER_ALIGNMENT

    override fun getTooltipText(): String {
        val destination = AktarSettings.getInstance().defaultDestination() ?: return "Aktar: set up where uploads go"
        return if (destination.fromApp) {
            "Aktar: uploads go to ${destination.name} through the Aktar app. ${AppBridge.getInstance().describe()}"
        } else {
            "Aktar: uploads go to ${destination.name}."
        }
    }

    override fun getClickConsumer(): Consumer<MouseEvent> = Consumer {
        if (AktarSettings.getInstance().all().isEmpty() && AppBridge.getInstance().state == BridgeState.Off) {
            AktarFlows.setUp(project)
        } else {
            AktarFlows.chooseDestination(project)
        }
    }

    override fun dispose() {
        statusBar = null
    }
}
