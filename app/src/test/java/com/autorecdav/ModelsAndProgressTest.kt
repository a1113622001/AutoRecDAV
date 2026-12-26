package com.autorecdav

import com.autorecdav.ai.AutoTranscribeManager
import com.autorecdav.ai.ChunkTranscribeState
import com.autorecdav.ai.DayTranscriptBundle
import com.autorecdav.ai.ModelDiscoveryClient
import com.autorecdav.ai.TranscriptSegment
import com.autorecdav.playback.RemoteRecordingEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsAndProgressTest {

    @Test
    fun parseModelIds_sortsAudioAndChatAppropriatelyAndDeduplicates() {
        val json = """
        {
          "data": [
            {"id": "deepseek-v4.1-flash-1214"},
            {"id": "FunAudioLLM/SenseVoiceSmall"},
            {"id": "BAAI/bge-m3"},
            {"id": "XingChenAGI/XingChenASR-Diarize-V3.0"},
            {"id": "FunAudioLLM/SenseVoiceSmall"},
            {"id": "Qwen/Qwen3-ASR-1.7B"}
          ]
        }
        """.trimIndent()

        val audioSorted = ModelDiscoveryClient.parseModelIds(json, preferAudio = true)
        assertEquals(5, audioSorted.size)
        assertTrue(audioSorted.take(3).all { it.contains("SenseVoice") || it.contains("ASR") })

        val chatSorted = ModelDiscoveryClient.parseModelIds(json, preferAudio = false)
        assertEquals("deepseek-v4.1-flash-1214", chatSorted.first())
    }

    @Test
    fun buildStatusList_reportsDoneRunningFailedAndPendingAccurately() {
        val remotes = listOf(
            RemoteRecordingEntry("rec_20261226_100000.m4a", 10000L, "p/1", "u/1"),
            RemoteRecordingEntry("rec_20261226_103000.m4a", 10000L, "p/2", "u/2"),
            RemoteRecordingEntry("rec_20261226_110000.m4a", 10000L, "p/3", "u/3"),
            RemoteRecordingEntry("call_20261226_113000.mp3", 5000L, "p/4", "u/4")
        )
        val bundle = DayTranscriptBundle(
            dateStr = "2026-12-26",
            segments = listOf(
                TranscriptSegment("2026-12-26", "rec_20261226_100000.m4a", "rec", 36000.0, 36010.0, "", "测试转写文本")
            )
        )
        val list = AutoTranscribeManager.buildStatusList(
            remoteFiles = remotes,
            bundle = bundle,
            failedMap = mapOf("rec_20261226_110000.m4a" to "HTTP 402"),
            runningFile = "rec_20261226_103000.m4a"
        )

        val byName = list.associateBy { it.fileName }
        assertEquals(ChunkTranscribeState.DONE, byName["rec_20261226_100000.m4a"]!!.state)
        assertEquals(1, byName["rec_20261226_100000.m4a"]!!.segmentCount)
        assertEquals(ChunkTranscribeState.RUNNING, byName["rec_20261226_103000.m4a"]!!.state)
        assertEquals(ChunkTranscribeState.FAILED, byName["rec_20261226_110000.m4a"]!!.state)
        assertEquals(ChunkTranscribeState.PENDING, byName["call_20261226_113000.mp3"]!!.state)
        assertTrue(byName["call_20261226_113000.mp3"]!!.isCall)
    }
}
