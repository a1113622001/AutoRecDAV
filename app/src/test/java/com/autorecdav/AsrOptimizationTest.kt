package com.autorecdav

import com.autorecdav.ai.AiTextFilter
import com.autorecdav.ai.AsrApiClient
import com.autorecdav.ai.AutoTranscribeManager
import com.autorecdav.ai.ChunkTranscribeState
import com.autorecdav.ai.DayTranscriptBundle
import com.autorecdav.ai.TranscriptSegment
import com.autorecdav.playback.RemoteRecordingEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrOptimizationTest {

    @Test
    fun extractMeaningfulSpeech_salvagesRealSentenceFromNoisyChunk() {
        val noisyWithSpeech = "嗯。嗯嗯。现在是早上7点。嗯。🎼。嗯。😔啊。哦。。嗯嗯。嗯。"
        assertEquals("现在是早上7点。", AiTextFilter.extractMeaningfulSpeech(noisyWithSpeech))

        val pureNoise = "嗯。嗯嗯。🎼。😔啊。哦。。嗯，OK。。"
        assertEquals("", AiTextFilter.extractMeaningfulSpeech(pureNoise))
    }

    @Test
    fun bundle_roundTripsEmptyFilesAndMergesWithoutStaleEmptyEntries() {
        val local = DayTranscriptBundle(
            dateStr = "2026-12-27",
            segments = listOf(
                TranscriptSegment("2026-12-27", "rec_20261227_090000.m4a", "rec", 32400.0, 34200.0, "", "上午开会确认需求清单")
            ),
            emptyFiles = setOf("rec_20261227_020000.m4a", "rec_20261227_030000.m4a")
        )
        val cloud = DayTranscriptBundle(
            dateStr = "2026-12-27",
            segments = listOf(
                TranscriptSegment("2026-12-27", "rec_20261227_030000.m4a", "rec", 10800.0, 12600.0, "", "凌晨有简短提醒事项"),
                TranscriptSegment("2026-12-27", "rec_20261227_100000.m4a", "rec", 36000.0, 37800.0, "", "下午联系供应商确认发货")
            ),
            emptyFiles = setOf("rec_20261227_040000.m4a")
        )

        val merged = local.mergeWith(cloud)
        assertEquals(3, merged.segments.size)
        // rec_030000 now has real speech, so it must be removed from emptyFiles
        assertEquals(setOf("rec_20261227_020000.m4a", "rec_20261227_040000.m4a"), merged.emptyFiles)

        val reparsed = DayTranscriptBundle.fromJsonString(merged.toJsonString(), "2026-12-27")
        assertEquals(merged.emptyFiles, reparsed.emptyFiles)
        assertEquals(3, reparsed.segments.size)
    }

    @Test
    fun buildStatusList_tracksNoSpeechSeparatelyFromPending() {
        val remotes = listOf(
            RemoteRecordingEntry("rec_20261227_010000.m4a", 10_000L, "p/1", "u/1"),
            RemoteRecordingEntry("rec_20261227_020000.m4a", 10_000L, "p/2", "u/2"),
            RemoteRecordingEntry("rec_20261227_030000.m4a", 10_000L, "p/3", "u/3"),
            RemoteRecordingEntry("rec_20261227_040000.m4a", 10_000L, "p/4", "u/4"),
            RemoteRecordingEntry("rec_20261227_050000.m4a", 10_000L, "p/5", "u/5")
        )
        val bundle = DayTranscriptBundle(
            dateStr = "2026-12-27",
            segments = listOf(
                TranscriptSegment("2026-12-27", "rec_20261227_010000.m4a", "rec", 3600.0, 5400.0, "", "测试有效转写")
            ),
            emptyFiles = setOf("rec_20261227_020000.m4a")
        )
        val list = AutoTranscribeManager.buildStatusList(
            remoteFiles = remotes,
            bundle = bundle,
            failedMap = mapOf("rec_20261227_030000.m4a" to "HTTP 502"),
            runningFile = "rec_20261227_040000.m4a"
        ).associateBy { it.fileName }

        assertEquals(ChunkTranscribeState.DONE, list["rec_20261227_010000.m4a"]!!.state)
        assertEquals(ChunkTranscribeState.NO_SPEECH, list["rec_20261227_020000.m4a"]!!.state)
        assertEquals(ChunkTranscribeState.FAILED, list["rec_20261227_030000.m4a"]!!.state)
        assertEquals(ChunkTranscribeState.RUNNING, list["rec_20261227_040000.m4a"]!!.state)
        assertEquals(ChunkTranscribeState.PENDING, list["rec_20261227_050000.m4a"]!!.state)
    }

    @Test
    fun asrHelpers_fixDurationAndMimeType() {
        assertEquals(1800.0, AsrApiClient.resolveDurationSec(2.0, 1800.0), 0.01)
        assertEquals(1800.0, AsrApiClient.resolveDurationSec(-1.0, 1800.0), 0.01)
        assertEquals(82.5, AsrApiClient.resolveDurationSec(82.5, 80.0), 0.01)
        assertEquals("audio/mp4", AsrApiClient.audioMimeType("rec_20261227_000000.m4a"))
        assertEquals("audio/mpeg", AsrApiClient.audioMimeType("call_20261227_100000.mp3"))
        assertEquals("audio/ogg", AsrApiClient.audioMimeType("rec_20261227_000000.ogg"))
        assertFalse(AiTextFilter.isMeaningfulText("不行。"))
        assertTrue(AiTextFilter.isMeaningfulText("现在是早上7点。"))
    }
}
