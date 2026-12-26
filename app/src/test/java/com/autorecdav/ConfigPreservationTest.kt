package com.autorecdav

import com.autorecdav.model.AppConfig
import com.autorecdav.model.AudioProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigPreservationTest {

    @Test
    fun withMainUiSettings_preservesAllAiAndHiddenFields() {
        val original = AppConfig(
            webDavUrl = "https://old.example.com/dav",
            username = "u1",
            password = "p1",
            remoteBaseDir = "/phone-rec",
            profile = AudioProfile.AAC_64_MONO,
            chunkMinutes = 30,
            minFreeMbAlert = 1024,
            callRecTreeUri = "content://com.android.externalstorage.documents/tree/call_rec",
            aiEnabled = true,
            asrAutoRun = true,
            aiAutoSyncSummary = false,
            asrApiBase = "https://custom-asr.example.com/v1",
            asrApiKey = "test-asr-key-placeholder",
            asrModel = "Qwen/Qwen3-ASR-1.7B",
            asrCallModel = "XingChenAGI/XingChenASR-Diarize-V3.0",
            llmApiBase = "https://custom-llm.example.com/v1",
            llmApiKey = "test-llm-key-placeholder",
            llmModel = "my-llm-model"
        )

        val updated = original.withMainUiSettings(
            webDavUrl = "https://new.example.com/dav",
            username = "u2",
            password = "p2",
            remoteBaseDir = "/new-rec",
            profile = AudioProfile.OPUS_48_MONO,
            chunkMinutes = 15,
            autoDeleteAfterUpload = false,
            strictVerifySize = true,
            wifiOnly = true,
            autoResumeAfterInterrupt = false,
            autoStartOnBoot = true,
            captureInternalAudio = true,
            deleteOriginalCallRec = true
        )

        // Main UI fields updated
        assertEquals("https://new.example.com/dav", updated.webDavUrl)
        assertEquals("u2", updated.username)
        assertEquals("p2", updated.password)
        assertEquals("/new-rec", updated.remoteBaseDir)
        assertEquals(AudioProfile.OPUS_48_MONO, updated.profile)
        assertEquals(15, updated.chunkMinutes)
        assertEquals(false, updated.autoDeleteAfterUpload)
        assertEquals(true, updated.wifiOnly)
        assertEquals(true, updated.captureInternalAudio)
        assertEquals(true, updated.deleteOriginalCallRec)

        // AI, call SAF URI, and alert threshold strictly preserved
        assertEquals(1024, updated.minFreeMbAlert)
        assertEquals("content://com.android.externalstorage.documents/tree/call_rec", updated.callRecTreeUri)
        assertTrue(updated.aiEnabled)
        assertTrue(updated.asrAutoRun)
        assertEquals(false, updated.aiAutoSyncSummary)
        assertEquals("https://custom-asr.example.com/v1", updated.asrApiBase)
        assertEquals("test-asr-key-placeholder", updated.asrApiKey)
        assertEquals("Qwen/Qwen3-ASR-1.7B", updated.asrModel)
        assertEquals("XingChenAGI/XingChenASR-Diarize-V3.0", updated.asrCallModel)
        assertEquals("https://custom-llm.example.com/v1", updated.llmApiBase)
        assertEquals("test-llm-key-placeholder", updated.llmApiKey)
        assertEquals("my-llm-model", updated.llmModel)
    }
}
