package com.autorecdav.ai

import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.util.SharedHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** 非瞬时 ASR 错误（如 400/401/402/403/404/413/415/422、响应解析失败），严禁重复上传整片音频。 */
internal class NonRetryableAsrException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** 任务被用户主动取消（区别于 SocketTimeoutException），不记入 failed_files.json。 */
internal class AsrCancelledException(message: String = "ASR 任务已取消") : IOException(message)

object AiTextFilter {
    private val EMOJI_REGEX = Regex("[\\x{10000}-\\x{10FFFF}]")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val STRIP_PUNCT_REGEX = Regex("[\\s\\.,!?;:~—\\-…·。，！？；：、（）()\\[\\]\"'“”‘’ぁ-んァ-ヶー가-힣]+")
    private val FILLER_CJK_REGEX = Regex("[嗯啊哦呃诶哼哈呵呀]")
    private val LATIN_WORD_REGEX = Regex("[a-zA-Z]+")
    private val CJK_REGEX = Regex("[\\u4e00-\\u9fff]")
    private val CLAUSE_SPLIT_REGEX = Regex("(?<=[。！？!?；;\\n])")
    private val ENGLISH_FILLERS = setOf("yeah", "okay", "ok", "uh", "um", "hmm", "hm", "oh", "ah")
    private const val FILLER_PUNCT_CHARS = ".,!?;:~—-…·。，！？；：、（）()[]\"'“”‘’"
    private const val FILLER_CJK_CHARS = "嗯啊哦呃诶哎哼哈呵呀嘛喂"
    private const val FILLER_CJK_CORE = "嗯啊哦呃诶哼哈呵呀"

    fun clean(text: String): String {
        return text.replace(EMOJI_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    /**
     * 严格 O(n) 线性扫描判定字符串是否仅由空白/标点/语气词/日韩假名构成。
     * 彻底替换原嵌套量词正则 ^(?:[...]+|嗯+|...)+$，杜绝灾难性回溯（ReDoS）占满单核 CPU。
     */
    internal fun isFillerOnly(text: String): Boolean {
        val n = text.length
        if (n == 0) return false
        var i = 0
        while (i < n) {
            val c = text[i]
            when {
                c.isWhitespace() || c in FILLER_PUNCT_CHARS -> i++
                c in FILLER_CJK_CHARS -> i++
                c in '\u3041'..'\u3093' || c in '\u30A1'..'\u30F6' || c == 'ー' -> i++
                c in '\uAC00'..'\uD7A3' -> i++
                matchesAsciiIgnoreCase(text, i, "yeah") -> i += 4
                matchesAsciiIgnoreCase(text, i, "okay") -> i += 4
                matchesAsciiIgnoreCase(text, i, "ok") -> i += 2
                matchesAsciiIgnoreCase(text, i, "uh") -> i += 2
                matchesAsciiIgnoreCase(text, i, "um") -> i += 2
                (c == 'h' || c == 'H') && i + 1 < n && (text[i + 1] == 'm' || text[i + 1] == 'M') -> {
                    i += 2
                    while (i < n && (text[i] == 'm' || text[i] == 'M')) i++
                }
                else -> return false
            }
        }
        return true
    }

    private fun matchesAsciiIgnoreCase(text: String, offset: Int, targetLower: String): Boolean {
        val len = targetLower.length
        if (offset + len > text.length) return false
        for (k in 0 until len) {
            if (text[offset + k].lowercaseChar() != targetLower[k]) return false
        }
        return true
    }

    /** 过滤仅含语气词、日/韩假名幻觉或标点的无效转写，避免污染每日纪要 */
    fun isMeaningfulText(text: String): Boolean = isMeaningfulCleaned(clean(text))

    private fun isMeaningfulCleaned(t: String): Boolean {
        if (t.isEmpty()) return false
        val stripped = t.replace(STRIP_PUNCT_REGEX, "")
        if (stripped.length < 4) return false
        if (isFillerOnly(t)) return false
        val fillerCount = FILLER_CJK_REGEX.findAll(stripped).count()
        if (fillerCount.toDouble() / stripped.length.coerceAtLeast(1) >= 0.55) return false

        val latinWords = LATIN_WORD_REGEX.findAll(t.lowercase()).map { it.value }.toList()
        val nonFillerCjk = CJK_REGEX.findAll(stripped).count { it.value !in FILLER_CJK_CORE }
        if (nonFillerCjk < 3 && latinWords.isNotEmpty() && latinWords.all { it in ENGLISH_FILLERS }) {
            return false
        }
        return true
    }

    /**
     * 逐句剥离纯语气词、底噪重复「嗯/啊/哦」与表情/假名幻觉，避免半小时长切片中少量有效人声被整体误杀。
     */
    fun extractMeaningfulSpeech(text: String): String {
        val cleaned = clean(text)
        if (cleaned.isEmpty()) return ""
        if (isMeaningfulCleaned(cleaned)) return cleaned
        val clauses = cleaned.split(CLAUSE_SPLIT_REGEX)
            .map { clean(it) }
            .filter { it.isNotEmpty() && isMeaningfulCleaned(it) }
        return clauses.joinToString(" ").trim()
    }
}

/** 共用 OpenAI 兼容 /v1/models 模型列表拉取工具 */
object ModelDiscoveryClient {
    private val AUDIO_KEYWORDS = listOf("asr", "sense", "whisper", "voice", "audio", "diarize", "paraformer", "tele", "speech")

    private val http = SharedHttpClient.newClient(
        connectTimeoutMs = 15_000L,
        readTimeoutMs = 25_000L
    )

    fun fetchModels(apiBase: String, apiKey: String, preferAudio: Boolean): List<String> {
        val baseUrl = apiBase.trim().trimEnd('/')
        require(baseUrl.startsWith("http://", true) || baseUrl.startsWith("https://", true)) {
            "接口地址必须以 http:// 或 https:// 开头"
        }
        val reqBuilder = Request.Builder()
            .url("$baseUrl/models")
            .get()
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
        }
        http.newCall(reqBuilder.build()).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("拉取模型失败 (HTTP ${resp.code}): ${bodyStr.take(160)}")
            }
            return parseModelIds(bodyStr, preferAudio)
        }
    }

    internal fun parseModelIds(jsonRaw: String, preferAudio: Boolean): List<String> {
        val root = JSONObject(jsonRaw)
        val arr = root.optJSONArray("data") ?: return emptyList()
        val ids = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
            if (id.isNotEmpty() && seen.add(id)) {
                ids.add(id)
            }
        }
        return if (preferAudio) {
            ids.sortedWith(
                compareByDescending<String> { id ->
                    val low = id.lowercase()
                    AUDIO_KEYWORDS.any { low.contains(it) }
                }.thenBy { it.lowercase() }
            )
        } else {
            ids.sortedWith(
                compareByDescending<String> { id ->
                    val low = id.lowercase()
                    !AUDIO_KEYWORDS.any { low.contains(it) } && !low.contains("embed") && !low.contains("rerank") && !low.contains("bge-")
                }.thenBy { it.lowercase() }
            )
        }
    }
}

/** 独立转文字 API 客户端（兼容 OpenAI /v1/audio/transcriptions） */
class AsrApiClient(
    apiBase: String,
    private val apiKey: String,
    private val defaultModel: String,
    private val callModel: String
) {
    private val baseUrl = apiBase.trim().trimEnd('/')
    // 禁用 OkHttp 隐式连接重试，避免在显式退避重试外层再额外重传整片大音频
    private val http = SharedHttpClient.newClient(
        connectTimeoutMs = 20_000L,
        readTimeoutMs = 180_000L,
        writeTimeoutMs = 180_000L,
        retryOnConnectionFailure = false
    )

    fun transcribeFile(
        audioFile: File,
        dateStr: String,
        startSecOfDay: Double,
        isCall: Boolean,
        fallbackDurationSec: Double = 60.0,
        shouldCancel: () -> Boolean = { false }
    ): List<TranscriptSegment> {
        require(baseUrl.startsWith("http://", true) || baseUrl.startsWith("https://", true)) {
            "ASR 接口地址必须以 http:// 或 https:// 开头"
        }
        val model = (if (isCall && callModel.isNotBlank()) callModel else defaultModel).trim()
        require(model.isNotEmpty()) { "尚未配置 ASR 转文字模型 ID" }

        val formBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart(
                "file",
                audioFile.name,
                audioFile.asRequestBody(audioMimeType(audioFile.name).toMediaType())
            )
        if (!isCall) {
            formBuilder.addFormDataPart("language", "zh")
        }

        val reqBuilder = Request.Builder()
            .url("$baseUrl/audio/transcriptions")
            .post(formBuilder.build())
        if (apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
        }

        var lastError: Exception? = null
        val maxAttempts = 3
        for (attempt in 1..maxAttempts) {
            if (shouldCancel()) throw AsrCancelledException()
            try {
                http.newCall(reqBuilder.build()).execute().use { resp ->
                    if (isRetryableHttpCode(resp.code) && attempt < maxAttempts) {
                        lastError = IOException("ASR 暂不可用 (HTTP ${resp.code})")
                        sleepCancelable(3_000L * attempt, shouldCancel)
                        return@use
                    }
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val msg = "ASR 失败 (HTTP ${resp.code}): ${bodyStr.take(160)}"
                        if (isRetryableHttpCode(resp.code)) {
                            throw IOException(msg)
                        }
                        throw NonRetryableAsrException(msg)
                    }
                    return try {
                        parseResponse(bodyStr, audioFile.name, dateStr, startSecOfDay, isCall, model, fallbackDurationSec)
                    } catch (e: JSONException) {
                        throw NonRetryableAsrException("ASR 响应 JSON 解析失败: ${e.message}", e)
                    }
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < maxAttempts && isRetryableException(e) && !shouldCancel()) {
                    sleepCancelable(3_000L * attempt, shouldCancel)
                } else {
                    throw e
                }
            }
        }
        throw lastError ?: IOException("ASR 请求失败")
    }

    private fun sleepCancelable(totalMs: Long, shouldCancel: () -> Boolean) {
        var remaining = totalMs
        while (remaining > 0L) {
            if (shouldCancel()) throw AsrCancelledException()
            val step = remaining.coerceAtMost(250L)
            try {
                Thread.sleep(step)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                throw AsrCancelledException("ASR 等待被中断")
            }
            remaining -= step
        }
    }

    private fun parseResponse(
        jsonRaw: String,
        fileName: String,
        dateStr: String,
        fileStartSec: Double,
        isCall: Boolean,
        model: String,
        fallbackDurationSec: Double
    ): List<TranscriptSegment> {
        val obj = JSONObject(jsonRaw)
        val kind = if (isCall) "call" else "rec"
        val segsArr = obj.optJSONArray("segments")
        if (segsArr != null && segsArr.length() > 0) {
            val out = mutableListOf<TranscriptSegment>()
            for (i in 0 until segsArr.length()) {
                val item = segsArr.optJSONObject(i) ?: continue
                val rawTxt = AiTextFilter.clean(item.optString("text", ""))
                val txt = if (isCall) rawTxt else AiTextFilter.extractMeaningfulSpeech(rawTxt)
                if (txt.isEmpty()) continue
                val st = fileStartSec + item.optDouble("start", 0.0)
                val ed = fileStartSec + item.optDouble("end", item.optDouble("start", 0.0) + 2.0)
                val spkRaw = item.optString("speaker", "")
                val spk = if (spkRaw.isNotBlank()) "说话人$spkRaw" else ""
                out.add(TranscriptSegment(dateStr, fileName, kind, st, ed, spk, txt, model))
            }
            return out
        }

        val rawFullText = AiTextFilter.clean(obj.optString("text", ""))
        val fullText = if (isCall) rawFullText else AiTextFilter.extractMeaningfulSpeech(rawFullText)
        if (fullText.isEmpty()) {
            return emptyList()
        }
        val usageSec = obj.optJSONObject("usage")?.let { u ->
            if (u.has("seconds") && !u.isNull("seconds")) u.optDouble("seconds", -1.0) else -1.0
        } ?: -1.0
        val dur = resolveDurationSec(usageSec, fallbackDurationSec)
        return listOf(
            TranscriptSegment(
                dateStr = dateStr,
                fileName = fileName,
                kind = kind,
                startSecOfDay = fileStartSec,
                endSecOfDay = fileStartSec + dur.coerceAtLeast(1.0),
                speaker = "",
                text = fullText,
                asrModel = model
            )
        )
    }

    companion object {
        private val RETRYABLE_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)

        internal fun isRetryableHttpCode(code: Int): Boolean = code in RETRYABLE_HTTP_CODES

        internal fun isRetryableException(e: Throwable): Boolean = when (e) {
            is NonRetryableAsrException,
            is AsrCancelledException,
            is JSONException,
            is IllegalArgumentException,
            is InterruptedException -> false
            is IOException -> true
            else -> false
        }

        internal fun audioMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
            "m4a", "mp4" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "ogg", "opus" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            else -> "application/octet-stream"
        }

        /**
         * 部分兼容网关（如长切片走 SenseVoiceSmall）会误返回 usage.seconds=2，
         * 当返回值明显小于音频估算时长时自动回退至估算时长，避免时间轴锚点失真。
         */
        internal fun resolveDurationSec(reportedSec: Double, fallbackDurationSec: Double): Double {
            val fb = fallbackDurationSec.coerceAtLeast(1.0)
            if (reportedSec <= 0.0 || reportedSec.isNaN()) return fb
            if (fb >= 30.0 && reportedSec < fb * 0.2) return fb
            return reportedSec.coerceAtLeast(1.0)
        }
    }
}

/** 独立大模型 API 客户端（兼容 OpenAI /v1/chat/completions，适配思考型模型） */
class LlmApiClient(
    apiBase: String,
    private val apiKey: String,
    private val model: String
) {
    private val baseUrl = apiBase.trim().trimEnd('/')
    private val http = SharedHttpClient.newClient(
        connectTimeoutMs = 20_000L,
        readTimeoutMs = 240_000L,
        writeTimeoutMs = 60_000L,
        retryOnConnectionFailure = false
    )

    fun chat(systemPrompt: String, userPrompt: String, maxTokens: Int = 8000): String {
        require(baseUrl.startsWith("http://", true) || baseUrl.startsWith("https://", true)) {
            "大模型接口地址必须以 http:// 或 https:// 开头"
        }
        require(model.isNotBlank()) { "尚未配置大模型 ID" }

        var curMaxTokens = maxTokens
        var lastError: Exception? = null
        var retriedForLength = false
        for (attempt in 1..3) {
            try {
                val messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(JSONObject().put("role", "user").put("content", userPrompt))

                val payload = JSONObject()
                    .put("model", model.trim())
                    .put("temperature", 0.2)
                    .put("max_tokens", curMaxTokens)
                    .put("messages", messages)
                    .toString()

                val reqBuilder = Request.Builder()
                    .url("$baseUrl/chat/completions")
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
                }

                http.newCall(reqBuilder.build()).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (AsrApiClient.isRetryableHttpCode(resp.code) && attempt < 3) {
                        Thread.sleep(2_000L * attempt)
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        val msg = "大模型失败 (HTTP ${resp.code}): ${bodyStr.take(160)}"
                        if (AsrApiClient.isRetryableHttpCode(resp.code)) {
                            throw IOException(msg)
                        }
                        throw NonRetryableAsrException(msg)
                    }
                    val root = JSONObject(bodyStr)
                    val choice = root.getJSONArray("choices").getJSONObject(0)
                    val finishReason = choice.optString("finish_reason", "")
                    val msg = choice.getJSONObject("message")
                    val content = if (msg.isNull("content")) "" else msg.optString("content", "").trim()
                    if (finishReason == "length" && !retriedForLength && curMaxTokens < 16_000) {
                        retriedForLength = true
                        curMaxTokens = 16_000
                        return@use
                    }
                    if (finishReason == "length" && content.length < 400) {
                        throw IOException("大模型输出被截断（思考 token 耗尽 max_tokens=$curMaxTokens），请重试或更换非思考模型")
                    }
                    if (content.isNotBlank()) {
                        return if (finishReason == "length") {
                            "$content\n\n> 提示：输出触及 max_tokens=$curMaxTokens 上限，内容可能被截断。"
                        } else {
                            content
                        }
                    }
                    throw IOException("大模型返回空内容 (finish_reason=$finishReason)")
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 3 && AsrApiClient.isRetryableException(e)) {
                    Thread.sleep(2_000L * attempt)
                } else {
                    throw e
                }
            }
        }
        throw lastError ?: IOException("大模型请求失败")
    }

    fun testConnection(): String {
        val reply = chat("你是连通性测试助手。", "只回复 OK", maxTokens = 64)
        return "大模型连通成功（$model）→ $reply"
    }
}

/** 独立纪要生成器：严格区分「电话通话纪要」与「24h 环境录音纪要」 */
object AiSummaryBuilder {
    private const val MAP_CHUNK_CHARS = 12_000

    fun buildCallsSummary(llm: LlmApiClient, dateStr: String, callSegments: List<TranscriptSegment>): String {
        if (callSegments.isEmpty()) {
            return "# $dateStr 电话通话录音纪要\n\n当日暂无电话通话录音。"
        }
        val grouped = callSegments.groupBy { it.fileName }
            .entries.sortedBy { it.value.firstOrNull()?.startSecOfDay ?: 0.0 }
        val text = grouped.joinToString("\n\n") { (fname, segs) ->
            val st = TimelinePlanner.formatSecOfDay(segs.first().startSecOfDay)
            val ed = TimelinePlanner.formatSecOfDay(segs.last().endSecOfDay)
            val lines = segs.joinToString("\n") { s ->
                val spk = if (s.speaker.isNotBlank()) "[${s.speaker}] " else ""
                "[${TimelinePlanner.formatSecOfDay(s.startSecOfDay)}] $spk${s.text}"
            }
            "### 通话文件: $fname ($st - $ed)\n$lines"
        }

        val sys = "你是严谨的个人电话通话纪要助手。严格基于转写整理，绝不编造；保留 [HH:MM:SS] 锚点、说话人、订单号/尾号/约定，模糊词标注“疑似”。直接输出最终 Markdown，不要冗长推理。"
        val user = """请将以下 $dateStr 的电话通话录音整理为独立 Markdown 纪要：

# $dateStr 电话通话录音纪要

## 1. 通话总览
## 2. 逐通详情（保留起止时间、对方身份、关键节点 `[HH:MM:SS]`、结论）
## 3. 通话待办与跟进事项（无则写“暂无明确待办”）
## 4. 关键实体与检索词

---
$text"""
        return llm.chat(sys, user, maxTokens = 4000)
    }

    fun buildAmbientSummary(
        llm: LlmApiClient,
        dateStr: String,
        ambientSegments: List<TranscriptSegment>,
        onProgress: (String) -> Unit = {}
    ): String {
        if (ambientSegments.isEmpty()) {
            return "# $dateStr 24小时环境录音纪要\n\n当日暂无有效环境录音内容。"
        }
        val joined = ambientSegments.joinToString("\n") { s ->
            "[${TimelinePlanner.formatSecOfDay(s.startSecOfDay)}][${s.fileName}] ${s.text}"
        }
        val sys = "你是严谨的个人 24 小时环境录音整理助手。必须严格区分【真人面对面/事务沟通】与【背景媒体/视频/播客/游戏】，绝不把外放视频旁白当成本人待办。直接输出精炼 Markdown，不要冗长推理。"

        val digestInput = if (joined.length > MAP_CHUNK_CHARS) {
            val parts = joined.chunked(MAP_CHUNK_CHARS)
            parts.mapIndexed { idx, part ->
                onProgress("正在提炼环境录音第 ${idx + 1}/${parts.size} 段...")
                llm.chat(
                    sys,
                    "请精炼提炼以下 $dateStr 第 ${idx + 1}/${parts.size} 段 24h 环境录音（不要冗长推理，直接输出要点），拆成：A.疑似真人对话/事务（保留 `[HH:MM:SS]`）；B.背景媒体/视频主题（每主题1句）。\n\n$part",
                    maxTokens = 6000
                )
            }.joinToString("\n\n---\n\n")
        } else {
            joined
        }

        onProgress("正在汇总 24 小时环境录音纪要...")
        val user = """请将以下 $dateStr 的 24 小时环境录音整理为精炼紧凑的中文 Markdown 纪要：

# $dateStr 24小时环境录音纪要

## 1. 当日环境概览
## 2. 真人对话与事务记录（重点，保留 `[HH:MM:SS]`，疑似外放标注“疑似”）
## 3. 待办与提醒（仅来自真人对话，无则写“暂无明确待办”）
## 4. 背景媒体 / 视频 / 播客内容（折叠归类，每条 1 句 + 时间段）
## 5. 关键实体与检索词

---
$digestInput"""
        return llm.chat(systemPrompt = sys, userPrompt = user, maxTokens = 16000)
    }

    fun buildOverview(
        dateStr: String,
        callCount: Int,
        ambientCount: Int,
        callsMd: String,
        ambientMd: String,
        compactDate: String
    ): String {
        return buildString {
            appendLine("# $dateStr 每日录音总索引")
            appendLine()
            appendLine("- **电话通话录音**：`$callCount` 条片段 → `summary_calls_${compactDate}.md`")
            appendLine("- **24小时环境录音**：`$ambientCount` 条片段 → `summary_ambient_${compactDate}.md`")
            appendLine("- **带时间戳索引**：`transcript_${compactDate}.json`")
            appendLine()
            appendLine("---")
            appendLine()
            appendLine(callsMd.trim())
            appendLine()
            appendLine("---")
            appendLine()
            appendLine(ambientMd.trim())
        }
    }
}

/** 双模检索引擎：手工关键词精准检索（零费用本地）+ AI 语义问答检索 */
object AiSearchEngine {

    fun keywordSearch(segments: List<TranscriptSegment>, query: String, limit: Int = 40): List<SearchHit> {
        val tokens = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.lowercase() }
        if (tokens.isEmpty()) return emptyList()
        return segments
            .filter { seg ->
                val hay = "${seg.text} ${seg.speaker} ${seg.fileName}".lowercase()
                tokens.all { tok -> hay.contains(tok) }
            }
            .sortedBy { it.startSecOfDay }
            .take(limit)
            .map { SearchHit(it, score = 1.0) }
    }

    /** 轻量本地中文/英文字符 bigram 相关性召回（零外部向量依赖，适合手机端毫秒级运行） */
    fun selectRelevantSegments(
        segments: List<TranscriptSegment>,
        question: String,
        topK: Int = 18
    ): List<SearchHit> {
        if (segments.isEmpty()) return emptyList()
        val qClean = question.lowercase().replace(Regex("[\\s？?！!。，,、；;：:]+"), "")
        if (qClean.isEmpty()) return segments.take(topK).map { SearchHit(it, 0.0) }

        val qBigrams = mutableSetOf<String>()
        for (i in 0 until (qClean.length - 1)) {
            qBigrams.add(qClean.substring(i, i + 2))
        }
        val qChars = qClean.toSet()

        val scored = segments.map { seg ->
            val hay = "${seg.text} ${if (seg.isCall) "通话电话" else "环境"}".lowercase()
            var score = 0.0
            if (qClean.length >= 2 && hay.contains(qClean)) score += 6.0
            for (bg in qBigrams) {
                if (hay.contains(bg)) score += 2.0
            }
            for (ch in qChars) {
                if (hay.contains(ch)) score += 0.2
            }
            if (seg.isCall && (qClean.contains("电话") || qClean.contains("通话") || qClean.contains("客服"))) {
                score += 3.0
            }
            SearchHit(seg, score)
        }
        val positive = scored.filter { it.score > 0.6 }.sortedByDescending { it.score }.take(topK)
        return if (positive.isNotEmpty()) positive else segments.take(topK).map { SearchHit(it, 0.0) }
    }

    fun aiSearch(
        segments: List<TranscriptSegment>,
        llm: LlmApiClient,
        question: String
    ): AiSearchResult {
        val hits = selectRelevantSegments(segments, question, topK = 18)
        if (hits.isEmpty()) {
            return AiSearchResult("当天暂无已转写的录音记录可供 AI 检索。", emptyList())
        }
        val context = hits.joinToString("\n") { h ->
            val s = h.segment
            val tag = if (s.isCall) "通话" else "环境"
            val spk = if (s.speaker.isNotBlank()) "[${s.speaker}] " else ""
            "- [${s.dateStr} ${TimelinePlanner.formatSecOfDay(s.startSecOfDay)}][$tag][${s.fileName}] $spk${s.text}"
        }
        val answer = llm.chat(
            "你是个人录音库 AI 检索助手。仅依据带时间戳的证据回答问题；务必引用 `[YYYY-MM-DD HH:MM:SS]` 与来源（通话/环境），不要编造。直接输出简洁准确的中文答案，不要冗长推理。",
            "问题：$question\n\n证据片段：\n$context",
            maxTokens = 3000
        )
        return AiSearchResult(answer, hits)
    }
}
