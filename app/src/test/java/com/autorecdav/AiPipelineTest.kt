package com.autorecdav

import com.autorecdav.ai.AiSearchEngine
import com.autorecdav.ai.AiTextFilter
import com.autorecdav.ai.DayTranscriptBundle
import com.autorecdav.ai.TranscriptSegment
import com.autorecdav.util.AppLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiPipelineTest {

    @Test
    fun textFilter_removesNoiseAndKeepsRealSpeech() {
        assertFalse(AiTextFilter.isMeaningfulText("嗯。うん。Yeah. Okay."))
        assertFalse(AiTextFilter.isMeaningfulText("응. え？嗯嗯。"))
        assertFalse(AiTextFilter.isMeaningfulText("..."))
        assertTrue(AiTextFilter.isMeaningfulText("订单尾号2115已收到补发配件，没有问题了"))
        assertTrue(AiTextFilter.isMeaningfulText("明天上午十点把合同发我确认"))
    }

    @Test
    fun searchEngine_supportsKeywordAndRelevanceRecall() {
        val segs = listOf(
            TranscriptSegment("2026-12-26", "call_20261226_100500.mp3", "call", 36300.0, 36320.0, "说话人1", "客服来电核实设备售后补发配件"),
            TranscriptSegment("2026-12-26", "rec_20261226_145500.m4a", "rec", 53700.0, 53710.0, "", "记得把订单号写纸条发给对方"),
            TranscriptSegment("2026-12-26", "rec_20261226_195755.m4a", "rec", 71875.0, 71885.0, "", "超市采购矿泉水两箱合计80元")
        )

        val kwHits = AiSearchEngine.keywordSearch(segs, "客服 售后")
        assertEquals(1, kwHits.size)
        assertEquals("call_20261226_100500.mp3", kwHits[0].segment.fileName)

        val aiHits = AiSearchEngine.selectRelevantSegments(segs, "今天客服电话说了什么售后问题？", topK = 2)
        assertTrue(aiHits.isNotEmpty())
        assertEquals("call_20261226_100500.mp3", aiHits[0].segment.fileName)
    }

    @Test
    fun transcriptBundle_roundTripsJsonCompatibleWithPythonWorker() {
        val segs = listOf(
            TranscriptSegment("2026-12-26", "call_20261226_100500.mp3", "call", 36300.64, 36302.14, "说话人1", "你好，这边是售后客服", "asr-diarize")
        )
        val bundle = DayTranscriptBundle(
            dateStr = "2026-12-26",
            asrModel = "FunAudioLLM/SenseVoiceSmall",
            asrCallModel = "XingChenAGI/XingChenASR-Diarize-V3.0",
            llmModel = "example-llm-model",
            segments = segs
        )
        val raw = bundle.toJsonString()
        val parsed = DayTranscriptBundle.fromJsonString(raw, "2026-12-26")
        assertEquals(1, parsed.segments.size)
        assertTrue(parsed.segments[0].isCall)
        assertEquals("说话人1", parsed.segments[0].speaker)
        assertEquals(36300.64, parsed.segments[0].startSecOfDay, 0.01)
    }

    @Test
    fun appLogger_redactsApiKeys() {
        val out = AppLogger.redactSecrets("Authorization: Bearer sk-abc123def456ghi789 failed with pk-xyz987uvw654rst321")
        assertFalse(out.contains("sk-abc123"))
        assertFalse(out.contains("pk-xyz987"))
    }
}
