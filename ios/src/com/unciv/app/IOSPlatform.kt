package com.unciv.app

import com.unciv.logic.files.UncivFiles
import com.unciv.logic.negotiation.PlatformLlm
import com.unciv.ui.components.fonts.Fonts
import com.unciv.utils.Display
import com.unciv.utils.Log
import org.robovm.apple.foundation.NSNumber
import org.robovm.apple.foundation.NSURL
import org.robovm.apple.foundation.NSURLFileSystemProperty
import java.io.File

object IOSPlatform {
    @JvmStatic
    fun configure() {
        Log.backend = IOSLogBackend()
        val iosDisplay = IOSDisplay()
        Display.platform = iosDisplay
        Fonts.fontImplementation = IOSFont()
        UncivFiles.preferExternalStorage = false
        val modelsDir = File(
            System.getProperty("user.home"),
            "Documents/llm-models"
        ).apply { mkdirs() }
        excludeFromBackup(modelsDir)
        PlatformLlm.modelsDirectory = modelsDir
        PlatformLlm.orientationHandler = { _, inChat ->
            iosDisplay.setChatOrientationOverride(inChat)
        }
        // Capture the cleanup cutoff before a saver can create an active export.
        TemporaryExport.cleanupAbandoned()
        UncivFiles.saverLoader = IOSSaverLoader()
    }

    private fun excludeFromBackup(dir: File) {
        try {
            val url = NSURL(dir)
            url.setResourceValue(NSNumber.valueOf(true), NSURLFileSystemProperty.IsExcludedFromBackup.value())
        } catch (_: Throwable) {
            // Non-fatal if iOS refuses backup attribute modification
        }
    }
}
