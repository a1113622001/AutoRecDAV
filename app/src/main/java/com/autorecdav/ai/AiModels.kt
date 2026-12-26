package com.autorecdav.ai

import org.json.JSONArray
import org.json.JSONObject

data class TranscriptSegment(
    val dateStr: String,
    val fileName: String,
    val kind: String, // "call" or "rec"
    val startSecOfDay: Double,
    val endSecOfDay: Double,
    val speaker: String = "",
    val text: String,
    val asrModel: String = ""
) {
    val isCall: Boolean
        get() = kind == "call" || fileName.startsWith("call_")

    fun toJson(): JSONObject = JSONObject().apply {
        put("date_str", dateStr)
        put("file_name", fileName)
        put("kind", if (isCall) "call" else "rec")
        put("start_sec_of_day", startSecOfDay)
        put("end_sec_of_day", endSecOfDay)
        put("speaker", speaker)
        put("text", text)
        put("asr_model", asrModel)
    }

    companion object {
        fun fromJson(obj: JSONObject, fallbackDate: String): TranscriptSegment? {
            val text = obj.optString("text", "").trim()
            val fileName = obj.optString("file_name", obj.optString("file", "")).trim()
            if (text.isEmpty() || fileName.isEmpty()) return null
            val kind = obj.optString("kind", if (fileName.startsWith("call_")) "call" else "rec")
            val startSec = obj.optDouble("start_sec_of_day", obj.optDouble("startSecOfDay", 0.0))
            val endSec = obj.optDouble("end_sec_of_day", obj.optDouble("endSecOfDay", startSec))
            return TranscriptSegment(
                dateStr = obj.optString("date_str", obj.optString("date", fallbackDate)).ifBlank { fallbackDate },
                fileName = fileName,
                kind = kind,
                startSecOfDay = startSec,
                endSecOfDay = endSec,
                speaker = obj.optString("speaker", ""),
                text = text,
                asrModel = obj.optString("asr_model", "")
            )
        }
    }
}

data class DayTranscriptBundle(
    val dateStr: String,
    val asrModel: String = "",
    val asrCallModel: String = "",
    val llmModel: String = "",
    val segments: List<TranscriptSegment> = emptyList()
) {
    fun toJsonString(): String {
        val root = JSONObject()
        val callCount = segments.count { it.isCall }
        root.put("date", dateStr)
        root.put("asr_model", asrModel)
        root.put("asr_call_model", asrCallModel)
        root.put("llm_model", llmModel)
        root.put("total_segments", segments.size)
        root.put("call_segments", callCount)
        root.put("ambient_segments", segments.size - callCount)
        val arr = JSONArray()
        segments.forEach { arr.put(it.toJson()) }
        root.put("segments", arr)
        return root.toString(2)
    }

    companion object {
        fun fromJsonString(raw: String, fallbackDate: String): DayTranscriptBundle {
            val root = JSONObject(raw)
            val date = root.optString("date", fallbackDate).ifBlank { fallbackDate }
            val arr = root.optJSONArray("segments") ?: JSONArray()
            val list = ArrayList<TranscriptSegment>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                TranscriptSegment.fromJson(obj, date)?.let { list.add(it) }
            }
            return DayTranscriptBundle(
                dateStr = date,
                asrModel = root.optString("asr_model", ""),
                asrCallModel = root.optString("asr_call_model", ""),
                llmModel = root.optString("llm_model", ""),
                segments = list.sortedBy { it.startSecOfDay }
            )
        }
    }
}

data class SearchHit(
    val segment: TranscriptSegment,
    val score: Double
)

data class AiSearchResult(
    val answer: String,
    val citations: List<SearchHit>
)
