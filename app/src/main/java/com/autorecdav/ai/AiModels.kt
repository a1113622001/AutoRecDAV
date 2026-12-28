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
    val segments: List<TranscriptSegment> = emptyList(),
    val emptyFiles: Set<String> = emptySet()
) {
    /**
     * 合并本地与云端转写索引：保留双方已完成切片，已存在有效转写的切片自动移出 emptyFiles。
     */
    fun mergeWith(other: DayTranscriptBundle): DayTranscriptBundle {
        val segsByFile = linkedMapOf<String, List<TranscriptSegment>>()
        segments.groupBy { it.fileName }.forEach { (k, v) -> if (v.isNotEmpty()) segsByFile[k] = v }
        other.segments.groupBy { it.fileName }.forEach { (k, v) ->
            if (v.isNotEmpty()) {
                val existing = segsByFile[k]
                if (existing == null || v.sumOf { it.text.length } > existing.sumOf { it.text.length }) {
                    segsByFile[k] = v
                }
            }
        }
        val mergedEmpty = (emptyFiles + other.emptyFiles) - segsByFile.keys
        return DayTranscriptBundle(
            dateStr = dateStr.ifBlank { other.dateStr },
            asrModel = asrModel.ifBlank { other.asrModel },
            asrCallModel = asrCallModel.ifBlank { other.asrCallModel },
            llmModel = llmModel.ifBlank { other.llmModel },
            segments = segsByFile.values.flatten().sortedBy { it.startSecOfDay },
            emptyFiles = mergedEmpty.toSortedSet()
        )
    }

    fun toJsonString(pretty: Boolean = false): String {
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
        if (emptyFiles.isNotEmpty()) {
            val emptyArr = JSONArray()
            emptyFiles.sorted().forEach { emptyArr.put(it) }
            root.put("empty_files", emptyArr)
        }
        return if (pretty) root.toString(2) else root.toString()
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
            val emptyArr = root.optJSONArray("empty_files")
            val emptySet = linkedSetOf<String>()
            if (emptyArr != null) {
                for (i in 0 until emptyArr.length()) {
                    val fn = emptyArr.optString(i, "").trim()
                    if (fn.isNotEmpty()) emptySet.add(fn)
                }
            }
            val doneNames = list.map { it.fileName }.toSet()
            return DayTranscriptBundle(
                dateStr = date,
                asrModel = root.optString("asr_model", ""),
                asrCallModel = root.optString("asr_call_model", ""),
                llmModel = root.optString("llm_model", ""),
                segments = list.sortedBy { it.startSecOfDay },
                emptyFiles = (emptySet - doneNames).toSortedSet()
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
