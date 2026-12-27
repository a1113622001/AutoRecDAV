package com.autorecdav

import android.os.Build
import com.autorecdav.model.AppConfig
import com.autorecdav.model.AudioProfile
import com.autorecdav.util.PrivacyScreenHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyScreenTest {

    @Test
    fun appConfig_enablesPrivacyScreenByDefault() {
        val cfg = AppConfig()
        assertTrue(cfg.privacyScreenEnabled)
    }

    @Test
    fun withMainUiSettings_preservesOrUpdatesPrivacyFlag() {
        val offCfg = AppConfig(privacyScreenEnabled = false)
        val preserved = offCfg.withMainUiSettings(
            webDavUrl = "https://dav.example.com",
            username = "u",
            password = "p",
            remoteBaseDir = "/phone-rec",
            profile = AudioProfile.AAC_64_MONO,
            chunkMinutes = 30,
            autoDeleteAfterUpload = true,
            strictVerifySize = true,
            wifiOnly = false,
            autoResumeAfterInterrupt = true,
            autoStartOnBoot = false,
            captureInternalAudio = false,
            deleteOriginalCallRec = false
        )
        assertFalse(preserved.privacyScreenEnabled)

        val reEnabled = preserved.withMainUiSettings(
            webDavUrl = "https://dav.example.com",
            username = "u",
            password = "p",
            remoteBaseDir = "/phone-rec",
            profile = AudioProfile.AAC_64_MONO,
            chunkMinutes = 30,
            autoDeleteAfterUpload = true,
            strictVerifySize = true,
            wifiOnly = false,
            autoResumeAfterInterrupt = true,
            autoStartOnBoot = false,
            captureInternalAudio = false,
            deleteOriginalCallRec = false,
            privacyScreenEnabled = true
        )
        assertTrue(reEnabled.privacyScreenEnabled)
    }

    @Test
    fun privacyHelper_selectsCorrectStrategyPerApiLevel() {
        // Android 8–11: FLAG_SECURE only
        assertTrue(PrivacyScreenHelper.shouldUseFlagSecure(Build.VERSION_CODES.O))
        assertFalse(PrivacyScreenHelper.shouldUseRecentsApi(Build.VERSION_CODES.O))
        assertFalse(PrivacyScreenHelper.shouldApplyBlur(Build.VERSION_CODES.R, enabled = true))

        // Android 12: FLAG_SECURE + RenderEffect blur
        assertTrue(PrivacyScreenHelper.shouldUseFlagSecure(Build.VERSION_CODES.S))
        assertFalse(PrivacyScreenHelper.shouldUseRecentsApi(Build.VERSION_CODES.S))
        assertTrue(PrivacyScreenHelper.shouldApplyBlur(Build.VERSION_CODES.S, enabled = true))
        assertFalse(PrivacyScreenHelper.shouldApplyBlur(Build.VERSION_CODES.S, enabled = false))

        // Android 13+: setRecentsScreenshotEnabled + RenderEffect blur
        assertFalse(PrivacyScreenHelper.shouldUseFlagSecure(Build.VERSION_CODES.TIRAMISU))
        assertTrue(PrivacyScreenHelper.shouldUseRecentsApi(Build.VERSION_CODES.TIRAMISU))
        assertTrue(PrivacyScreenHelper.shouldApplyBlur(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, enabled = true))
        assertEquals(false, PrivacyScreenHelper.shouldApplyBlur(Build.VERSION_CODES.UPSIDE_DOWN_CAKE, enabled = false))
    }
}
