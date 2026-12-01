package com.unciv.ui.popups.options

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.unciv.logic.commitments.llm.MobileModelSpec
import com.unciv.logic.negotiation.LlmSettings
import com.unciv.ui.components.extensions.addSeparator
import com.unciv.ui.components.extensions.disable
import com.unciv.ui.components.extensions.enable
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.input.onClick
import com.unciv.ui.components.widgets.UncivTextField
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.utils.Concurrency
import com.unciv.utils.launchOnGLThread

internal class AiModelsTab(
    optionsPopup: OptionsPopup
) : OptionsPopupTab(optionsPopup) {

    private val statusLabel = "Active: ${LlmSettings.statusDescription()}".toLabel(Color.GOLD, 16)
    private val folderLabel = "Storage: ${LlmSettings.modelManager.modelsDir().absolutePath}".toLabel(Color.GRAY, 12)
    private var showLegacyModels = false

    override fun lateInitialize() {
        rebuildContent()
        super.lateInitialize()
    }

    private fun rebuildContent() {
        clear()
        addHeader("On-Device AI Language Models")
        statusLabel.setText("Active: ${LlmSettings.statusDescription()}")
        folderLabel.setText("Storage: ${LlmSettings.modelManager.modelsDir().absolutePath}")
        add(statusLabel).colspan(2).center().row()
        add(folderLabel).colspan(2).center().padBottom(4f).row()

        val guide = "★ Default is your preferred model (saved across launches). ⚡ Fastest Fallback (LFM2.5 1.2B, ~730 MB) " +
            "answers in ~1s and is used automatically if your default is not downloaded or memory is tight. " +
            "Larger 3B-4B models give richer prose in ~2-4s."
        val guideLabel = guide.toLabel(Color.LIGHT_GRAY, 13).apply { wrap = true }
        add(guideLabel).colspan(2).width(540f).left().padBottom(8f).row()
        addSeparator()

        val selectedDefault = LlmSettings.selectedDefaultSpec()

        for (spec in MobileModelSpec.primaryCatalog()) {
            addModelCard(spec, isDefault = spec.id.equals(selectedDefault.id, ignoreCase = true))
        }

        val customList = LlmSettings.modelManager.customModels()
        if (customList.isNotEmpty()) {
            add("Custom GGUF Models (Detected in llm-models/)".toLabel(Color.CYAN, 16)).colspan(2).left().padTop(8f).row()
            for (spec in customList) {
                addModelCard(spec, isDefault = spec.id.equals(selectedDefault.id, ignoreCase = true))
            }
        }

        add("Bring Your Own Model (Custom .gguf URL)".toLabel(Color.GOLD, 15)).colspan(2).left().padTop(8f).row()
        val urlField = UncivTextField("https://huggingface.co/.../model.gguf")
        val customDlBtn = "Download Custom GGUF".toTextButton().apply {
            onClick {
                val url = urlField.text.trim()
                if (url.isBlank()) {
                    statusLabel.setText("Paste an https:// link to a .gguf file first.")
                    return@onClick
                }
                disable()
                setText("Downloading...")
                Concurrency.run("Download Custom GGUF") {
                    try {
                        val customSpec = LlmSettings.modelManager.downloadCustomUrl(url) { doneMb, totalMb ->
                            launchOnGLThread {
                                val totalStr = if (totalMb > 0) " / $totalMb MB" else " MB"
                                setText("Downloading $doneMb$totalStr")
                            }
                        }
                        LlmSettings.selectModel(customSpec.id)
                        launchOnGLThread { rebuildContent() }
                    } catch (e: Throwable) {
                        launchOnGLThread {
                            enable()
                            setText("Retry Custom Download")
                            statusLabel.setText("Custom download failed: ${e.message ?: e.javaClass.simpleName}")
                        }
                    }
                }
            }
        }
        add(urlField).width(350f).left().pad(4f)
        add(customDlBtn).right().pad(4f).row()
        addSeparator()

        val legacyBtnText = if (showLegacyModels) "Hide Legacy Models" else "Show Legacy Models - Not Recommended"
        val legacyToggle = legacyBtnText.toTextButton().apply {
            onClick {
                showLegacyModels = !showLegacyModels
                rebuildContent()
            }
        }
        add(legacyToggle).colspan(2).center().padTop(6f).padBottom(6f).row()
        if (showLegacyModels) {
            for (spec in MobileModelSpec.legacyCatalog()) {
                addModelCard(spec, isDefault = spec.id.equals(selectedDefault.id, ignoreCase = true))
            }
        }
    }

    private fun addModelCard(spec: MobileModelSpec, isDefault: Boolean) {
        val isDownloaded = LlmSettings.modelManager.isDownloaded(spec)
        val isFallback = spec.id == MobileModelSpec.FASTEST_FALLBACK_ID

        val card = Table(BaseScreen.skin).apply { defaults().pad(3f).left() }
        val badgeText = buildString {
            if (isDefault) append("[★ DEFAULT] ")
            if (isFallback) append("[⚡ FASTEST FALLBACK] ")
        }
        val titleColor = when {
            isDefault -> Color.GOLD
            isFallback -> Color.CYAN
            else -> Color.WHITE
        }
        val titleLabel = "$badgeText${spec.displayName}".toLabel(titleColor, 15).apply { wrap = true }
        card.add(titleLabel).colspan(2).width(520f).left().row()

        val specsLine = "Speed: ${spec.speedLabel}  |  Size: ${spec.formattedSize()}  |  RAM: ${spec.recommendedRamGb} GB+"
        card.add(specsLine.toLabel(Color.LIGHT_GRAY, 13)).colspan(2).left().row()

        val bestForLabel = "Best for: ${spec.bestFor}".toLabel(Color.WHITE, 13).apply { wrap = true }
        card.add(bestForLabel).colspan(2).width(520f).left().row()

        if (spec.caveat.isNotBlank()) {
            val noteColor = if (spec.isLegacy) Color.SALMON else Color.GRAY
            val noteLabel = "Note: ${spec.caveat}".toLabel(noteColor, 12).apply { wrap = true }
            card.add(noteLabel).colspan(2).width(520f).left().row()
        }

        val selectLabel = if (isDefault) "★ Default Selected" else "Set as ★ Default"
        val selectBtn = selectLabel.toTextButton().apply {
            if (isDefault) disable()
            onClick {
                LlmSettings.selectModel(spec.ollamaTag)
                if (isDownloaded) {
                    Concurrency.run("Preload selected LLM") {
                        LlmSettings.warmUpBackgroundModel()
                        launchOnGLThread { rebuildContent() }
                    }
                } else {
                    rebuildContent()
                }
            }
        }
        card.add(selectBtn).left().padTop(4f)

        if (!spec.isCustom) {
            val dlText = if (isDownloaded) "Downloaded (${spec.formattedSize()})" else "Download (${spec.formattedSize()})"
            val dlBtn = dlText.toTextButton().apply {
                if (isDownloaded) disable()
                onClick {
                    disable()
                    setText("Starting download...")
                    Concurrency.run("Settings Download LLM") {
                        try {
                            LlmSettings.modelManager.download(spec) { doneMb, totalMb ->
                                launchOnGLThread { setText("Downloading $doneMb / $totalMb MB") }
                            }
                            LlmSettings.lastAutoDownloadError = null
                            launchOnGLThread { rebuildContent() }
                        } catch (e: Throwable) {
                            launchOnGLThread {
                                enable()
                                setText("Retry Download (${spec.formattedSize()})")
                                statusLabel.setText("Download failed: ${e.message ?: e.javaClass.simpleName}")
                            }
                        }
                    }
                }
            }
            card.add(dlBtn).right().padTop(4f).row()
        } else {
            card.add("Local GGUF (${spec.formattedSize()})".toLabel(Color.LIME, 13)).right().padTop(4f).row()
        }

        if (isDownloaded) {
            val deleteBtn = "Delete ${spec.fileName}".toTextButton().apply {
                onClick {
                    LlmSettings.onDiplomacyClosed(immediate = true)
                    LlmSettings.modelManager.deleteModel(spec)
                    rebuildContent()
                }
            }
            card.add(deleteBtn).colspan(2).right().padTop(2f).row()
        }

        add(card).colspan(2).fillX().pad(4f).row()
        addSeparator()
    }
}
