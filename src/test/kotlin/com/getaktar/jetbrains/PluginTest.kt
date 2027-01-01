package com.getaktar.jetbrains

import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ProviderPreset
import com.getaktar.jetbrains.ide.AktarFileDropHandler
import com.getaktar.jetbrains.ide.AktarPasteProvider
import com.getaktar.jetbrains.ide.AktarSettings
import com.getaktar.jetbrains.ide.AktarStatusBarWidgetFactory
import com.getaktar.jetbrains.ide.AktarUploads
import com.getaktar.jetbrains.ide.EditorUploads
import com.getaktar.jetbrains.ide.PasteMode
import com.intellij.ide.PasteProvider
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.editor.FileDropHandler
import com.intellij.openapi.editor.actions.PasteAction
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.Producer
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/** The plugin inside a headless IDE: what plugin.xml registers loads, and the editor pieces behave. */
class PluginTest : BasePlatformTestCase() {
    fun `test extensions and actions are registered`() {
        assertTrue(ExtensionPointName<PasteProvider>("com.intellij.customPasteProvider").extensionList.first() is AktarPasteProvider)
        assertTrue(ExtensionPointName<FileDropHandler>("com.intellij.fileDropHandler").extensionList.any { it is AktarFileDropHandler })
        assertTrue(StatusBarWidgetFactory.EP_NAME.extensionList.any { it is AktarStatusBarWidgetFactory })
        assertTrue(Configurable.APPLICATION_CONFIGURABLE.extensionList.any { it.id == "com.getaktar.jetbrains.settings" })
        val actions = ActionManager.getInstance()
        for (id in listOf("Aktar.UploadSelected", "Aktar.ShareSelection", "Aktar.ToolsMenu", "Aktar.UploadFile", "Aktar.RecentUploads",
            "Aktar.ChooseDestination", "Aktar.SetUp", "Aktar.ConnectApp", "Aktar.DisconnectApp", "Aktar.AddFromTransfer",
            "Aktar.AddManually", "Aktar.RemoveDestination")) {
            assertNotNull(id, actions.getAction(id))
        }
    }

    fun `test settings keep destinations without keys and remember recent uploads`() {
        val settings = AktarSettings.getInstance()
        val destination = DestinationConfig(
            id = "ABC", name = "Test", preset = ProviderPreset.CLOUDFLARE_R2, endpoint = "https://x.r2.cloudflarestorage.com",
            region = "auto", bucket = "b", publicBaseURL = "https://f.example.com", objectPathTemplate = "{short}.{ext}",
            forcePathStyle = false, shortCache = true,
        )
        settings.upsert(destination)
        settings.setDefault("ABC")
        assertEquals(destination, settings.defaultDestination())
        val xml = com.intellij.util.xmlb.XmlSerializer.serialize(settings.state)
        val text = com.intellij.openapi.util.JDOMUtil.write(xml)
        assertTrue(text, text.contains("f.example.com"))
        assertFalse(text, text.contains("secret", ignoreCase = true))
        repeat(35) { settings.remember("https://f.example.com/$it", "f$it.png", "Test") }
        assertEquals(30, settings.recent().size)
        assertEquals("https://f.example.com/34", settings.recent().first().url)
        settings.remove("ABC")
        assertNull(settings.find("ABC"))
    }

    private fun context(transferable: Transferable): DataContext = DataContext { key ->
        when (key) {
            CommonDataKeys.EDITOR.name -> myFixture.editor
            CommonDataKeys.PROJECT.name -> project
            PasteAction.TRANSFERABLE_PROVIDER.name -> Producer { transferable }
            else -> null
        }
    }

    private fun imageTransferable(): Transferable = object : Transferable {
        override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
        override fun getTransferData(flavor: DataFlavor): Any = BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB)
    }

    fun `test paste is offered for images and files, not for text`() {
        myFixture.configureByText("notes.md", "Hello <caret>")
        val provider = AktarPasteProvider()
        AktarSettings.getInstance().pasteMode = PasteMode.ASK
        assertTrue(provider.isPasteEnabled(context(imageTransferable())))
        assertFalse(provider.isPasteEnabled(context(StringSelection("text"))))
        AktarSettings.getInstance().pasteMode = PasteMode.OFF
        assertFalse(provider.isPasteEnabled(context(imageTransferable())))
        AktarSettings.getInstance().pasteMode = PasteMode.ASK

        val pending = EditorUploads.pendingFromClipboard(imageTransferable())
        assertEquals(1, pending.size)
        assertTrue(pending[0].name, pending[0].name.startsWith("Pasted image ") && pending[0].name.endsWith(".png"))
        val png = pending[0].read()
        assertEquals(0x89.toByte(), png[0])
        assertEquals('P'.code.toByte(), png[1])
    }

    fun `test a pasted image is only encoded when it's read`() {
        val image = BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB)
        val transferable = object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
            override fun getTransferData(flavor: DataFlavor): Any = image
        }
        val pending = EditorUploads.pendingFromClipboard(transferable).single()
        assertEquals(48L, pending.size)
        // Drawn on after the paste: what's in the PNG says when it was made.
        image.setRGB(1, 1, 0xFF336699.toInt())
        assertEquals(0xFF336699.toInt(), ImageIO.read(pending.read().inputStream()).getRGB(1, 1))
    }

    fun `test link style and workspace variables come from the open file`() {
        val file = myFixture.addFileToProject("docs/guide/README.md", "x").virtualFile
        myFixture.configureFromExistingVirtualFile(file)
        assertEquals(com.getaktar.jetbrains.core.LinkStyle.MARKDOWN, EditorUploads.linkStyle(project, myFixture.editor))
        val context = AktarUploads.workspaceContext(project, file)
        assertEquals("README", context.document)
        assertEquals("docs/guide", context.documentFolder)
        myFixture.configureByText("Main.kt", "")
        assertEquals(com.getaktar.jetbrains.core.LinkStyle.PLAIN, EditorUploads.linkStyle(project, myFixture.editor))
    }
}
