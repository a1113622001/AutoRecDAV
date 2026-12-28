package com.autorecdav

import com.autorecdav.ai.AiTextFilter
import com.autorecdav.ai.AsrApiClient
import com.autorecdav.ai.AsrCancelledException
import com.autorecdav.ai.AutoTranscribeManager
import com.autorecdav.ai.ChunkTranscribeState
import com.autorecdav.ai.DayTranscriptBundle
import com.autorecdav.ai.NonRetryableAsrException
import com.autorecdav.ai.TranscriptSegment
import com.autorecdav.playback.RemoteRecordingEntry
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException

class AsrOptimizationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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

    @Test
    fun fillerOnly_handlesExtremeRepetitionInLinearTime() {
        val cases = listOf(
            "嗯".repeat(10_000) + "对",
            "。".repeat(10_000) + "对",
            " ".repeat(10_000) + "对",
            "hmm".repeat(5_000) + "x",
            "hmm ".repeat(5_000) + "ok",
            "うん".repeat(5_000) + "A",
            "응".repeat(5_000) + "ok!"
        )
        val startMs = System.currentTimeMillis()
        for (input in cases) {
            val expectedFillerOnly = input.endsWith("ok!") || input.endsWith("ok")
            assertEquals("input length=${input.length}", expectedFillerOnly, AiTextFilter.isFillerOnly(input))
            val meaningful = AiTextFilter.isMeaningfulText(input)
            if (input.startsWith("hmm") && input.endsWith("x")) {
                // Single non-space-separated Latin token falls outside ENGLISH_FILLERS; key guarantee is instant completion.
                assertTrue(meaningful)
            } else {
                assertFalse("long filler must not be treated as meaningful", meaningful)
            }
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue("linear scanner must finish quickly, took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun fillerOnly_matchesExpectedSemantics() {
        assertFalse(AiTextFilter.isFillerOnly(""))
        assertTrue(AiTextFilter.isFillerOnly("   "))
        assertTrue(AiTextFilter.isFillerOnly("嗯。うん。Yeah. Okay."))
        assertTrue(AiTextFilter.isFillerOnly("hm hmm hmmmm HM"))
        assertTrue(AiTextFilter.isFillerOnly("ok okay okayok okokay uh um"))
        assertTrue(AiTextFilter.isFillerOnly("嗯嗯啊啊哦哦呃呃诶诶哎哎哼哼哈哈呵呵呀呀嘛嘛喂喂"))
        assertFalse(AiTextFilter.isFillerOnly("ok对"))
        assertFalse(AiTextFilter.isFillerOnly("嗯嗯，明天开会"))
        assertFalse(AiTextFilter.isFillerOnly("h"))
        assertFalse(AiTextFilter.isFillerOnly("yes"))
    }

    @Test
    fun selectTargets_skipsFailedInAutoModeButAllowsManualRetry() {
        val remotes = listOf(
            RemoteRecordingEntry("rec_20261228_010000.m4a", 10_000L, "p/1", "u/1"),
            RemoteRecordingEntry("rec_20261228_020000.m4a", 10_000L, "p/2", "u/2"),
            RemoteRecordingEntry("rec_20261228_030000.m4a", 10_000L, "p/3", "u/3"),
            RemoteRecordingEntry("rec_20261228_040000.m4a", 10_000L, "p/4", "u/4")
        )
        val bundle = DayTranscriptBundle(
            dateStr = "2026-12-28",
            segments = listOf(
                TranscriptSegment("2026-12-28", "rec_20261228_010000.m4a", "rec", 3600.0, 5400.0, "", "已有转写")
            ),
            emptyFiles = setOf("rec_20261228_020000.m4a")
        )
        val failedMap = mapOf("rec_20261228_030000.m4a" to "HTTP 413")

        val autoTargets = AutoTranscribeManager.selectTargets(remotes, bundle, failedMap, skipFailed = true)
        assertEquals(listOf("rec_20261228_040000.m4a"), autoTargets.map { it.fileName })

        val manualTargets = AutoTranscribeManager.selectTargets(remotes, bundle, failedMap, skipFailed = false)
        assertEquals(listOf("rec_20261228_030000.m4a", "rec_20261228_040000.m4a"), manualTargets.map { it.fileName })

        val singleTarget = AutoTranscribeManager.selectTargets(
            remotes,
            bundle,
            failedMap,
            onlySingleFile = "rec_20261228_030000.m4a",
            skipFailed = true
        )
        assertEquals(listOf("rec_20261228_030000.m4a"), singleTarget.map { it.fileName })
    }

    @Test
    fun cleanupStaleStagedFiles_enforcesTtlAndMaxSizeWhileProtectingCurrent() {
        val dir = tempFolder.newFolder("asr_auto_tmp")
        val now = 1_000_000_000L

        val staleStage = File(dir, "old.m4a.stage").apply { writeBytes(ByteArray(100)); setLastModified(now - 20 * 60_000L) }
        val expiredAudio = File(dir, "expired.m4a").apply { writeBytes(ByteArray(100)); setLastModified(now - 7 * 3600_000L) }
        val oldestValid = File(dir, "oldest.m4a").apply { writeBytes(ByteArray(600)); setLastModified(now - 60_000L) }
        val newerValid = File(dir, "newer.m4a").apply { writeBytes(ByteArray(600)); setLastModified(now - 30_000L) }
        val protectedFile = File(dir, "current.m4a").apply { writeBytes(ByteArray(400)); setLastModified(now - 8 * 3600_000L) }

        AutoTranscribeManager.cleanupStaleStagedFiles(
            tmpDir = dir,
            nowMs = now,
            maxAgeMs = 6 * 3600_000L,
            maxDirBytes = 1000L,
            protectName = "current.m4a"
        )

        assertFalse(staleStage.exists())
        assertFalse(expiredAudio.exists())
        assertFalse(oldestValid.exists())
        assertTrue(newerValid.exists())
        assertTrue(protectedFile.exists())
    }

    @Test
    fun asrRetryPolicy_failsFastOnClientAndParseErrors() {
        for (code in listOf(408, 429, 500, 502, 503, 504)) {
            assertTrue("HTTP $code should retry", AsrApiClient.isRetryableHttpCode(code))
        }
        for (code in listOf(400, 401, 402, 403, 404, 413, 415, 422)) {
            assertFalse("HTTP $code must not retry", AsrApiClient.isRetryableHttpCode(code))
        }
        assertTrue(AsrApiClient.isRetryableException(IOException("reset")))
        assertTrue(AsrApiClient.isRetryableException(SocketTimeoutException("timeout")))
        assertFalse(AsrApiClient.isRetryableException(NonRetryableAsrException("HTTP 413")))
        assertFalse(AsrApiClient.isRetryableException(AsrCancelledException()))
        assertFalse(AsrApiClient.isRetryableException(JSONException("bad json")))
        assertFalse(AsrApiClient.isRetryableException(IllegalArgumentException("bad arg")))
    }
}
