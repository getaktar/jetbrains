package com.getaktar.jetbrains.ide

import com.getaktar.jetbrains.core.DestinationConfig
import com.getaktar.jetbrains.core.ObjectKey
import com.getaktar.jetbrains.core.ProviderPreset
import com.getaktar.jetbrains.core.PublicUrl
import com.getaktar.jetbrains.core.StorageCredentials
import com.getaktar.jetbrains.core.deriveR2Endpoint
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.Row
import com.intellij.ui.dsl.builder.panel
import java.util.UUID
import javax.swing.JComponent

/** Endpoint, bucket, public URL and keys, entered by hand. The bucket is checked before anything is saved. */
class ManualDestinationDialog(project: Project?) : DialogWrapper(project) {
    private val preset = ComboBox(ProviderPreset.entries.toTypedArray()).apply {
        renderer = textRenderer { it.displayName }
    }
    private val accountID = JBTextField()
    private val endpoint = JBTextField()
    private val region = JBTextField(ProviderPreset.CLOUDFLARE_R2.defaultRegion)
    private val bucket = JBTextField()
    private val publicBaseURL = JBTextField().apply { emptyText.text = "https://files.example.com" }
    private val accessKeyId = JBTextField()
    private val secretAccessKey = JBPasswordField()
    private lateinit var accountRow: Row
    private lateinit var endpointRow: Row
    private lateinit var regionRow: Row

    private val selected: ProviderPreset get() = preset.selectedItem as? ProviderPreset ?: ProviderPreset.CUSTOM_S3

    init {
        title = "Add a Destination"
        setOKButtonText("Check and Add")
        var previous = selected
        preset.addActionListener {
            val next = selected
            if (region.text.trim().isEmpty() || region.text.trim() == previous.defaultRegion) region.text = next.defaultRegion
            if (next == ProviderPreset.AMAZON_S3 && endpoint.text.isBlank()) endpoint.text = "https://s3.us-east-1.amazonaws.com"
            previous = next
            updateRows()
        }
        init()
        updateRows()
    }

    private fun updateRows() {
        val r2 = selected == ProviderPreset.CLOUDFLARE_R2
        if (::accountRow.isInitialized) {
            accountRow.visible(r2)
            endpointRow.visible(!r2)
            regionRow.visible(!r2)
        }
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Storage provider:") { cell(preset).align(AlignX.FILL) }
        accountRow = row("Cloudflare account ID:") { cell(accountID).align(AlignX.FILL).comment("32 hexadecimal characters, from the R2 overview page.") }
        endpointRow = row("Endpoint URL:") { cell(endpoint).align(AlignX.FILL) }
        regionRow = row("Region:") { cell(region).align(AlignX.FILL) }
        row("Bucket:") { cell(bucket).align(AlignX.FILL) }
        row("Public URL:") { cell(publicBaseURL).align(AlignX.FILL).comment("The links start with this, for example your bucket's custom domain.") }
        row("Access Key ID:") { cell(accessKeyId).align(AlignX.FILL) }
        row("Secret Access Key:") {
            cell(secretAccessKey).align(AlignX.FILL).comment("Kept in the IDE's password safe, never in settings files.")
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = preset

    private val httpUrl = Regex("^https?://[^\\s/]+", RegexOption.IGNORE_CASE)
    private val accountPattern = Regex("^[0-9a-f]{32}\\z", RegexOption.IGNORE_CASE)

    override fun doValidateAll(): List<ValidationInfo> {
        val problems = ArrayList<ValidationInfo>()
        if (selected == ProviderPreset.CLOUDFLARE_R2) {
            if (!accountPattern.matches(accountID.text.trim())) problems.add(ValidationInfo("The account ID is 32 hexadecimal characters.", accountID))
        } else {
            if (!httpUrl.containsMatchIn(endpoint.text.trim())) problems.add(ValidationInfo("Starts with https://", endpoint))
            if (region.text.isBlank()) problems.add(ValidationInfo("Required", region))
        }
        if (bucket.text.isBlank()) problems.add(ValidationInfo("Required", bucket))
        if (!httpUrl.containsMatchIn(publicBaseURL.text.trim())) problems.add(ValidationInfo("Starts with https://", publicBaseURL))
        if (accessKeyId.text.isBlank()) problems.add(ValidationInfo("Required", accessKeyId))
        if (secretAccessKey.password.isEmpty() || String(secretAccessKey.password).isBlank()) problems.add(ValidationInfo("Required", secretAccessKey))
        return problems
    }

    fun destination(): DestinationConfig {
        val chosen = selected
        val r2 = chosen == ProviderPreset.CLOUDFLARE_R2
        val account = if (r2) accountID.text.trim() else null
        val endpointValue = if (r2) deriveR2Endpoint(account!!) else endpoint.text.trim()
        return DestinationConfig(
            id = UUID.randomUUID().toString().uppercase(),
            name = "${chosen.displayName} · ${bucket.text.trim()}",
            preset = chosen,
            accountID = account,
            endpoint = endpointValue.replace(Regex("/+\\z"), ""),
            region = if (r2) "auto" else region.text.trim(),
            bucket = bucket.text.trim(),
            publicBaseURL = PublicUrl.normalizeBaseURL(publicBaseURL.text.trim()),
            objectPathTemplate = ObjectKey.DEFAULT_KEY_TEMPLATE,
            forcePathStyle = chosen.defaultForcePathStyle,
        )
    }

    fun credentials(): StorageCredentials = StorageCredentials(accessKeyId.text.trim(), String(secretAccessKey.password).trim())
}
