package com.autorecdav.webdav

import com.autorecdav.playback.RemoteRecordingEntry
import com.autorecdav.util.SharedHttpClient
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

interface RemoteStorageClient {
    fun ensureDirectoryRecursive(relativeDir: String)
    fun uploadFile(localFile: File, remoteRelativePath: String, contentType: String): Int
    fun getRemoteFileSize(remoteRelativePath: String): Long?
    fun deleteRemoteFile(remoteRelativePath: String): Boolean
}

/**
 * 基于开源 OkHttp 4.12.0（Apache-2.0）的标准 WebDAV 客户端。
 * 彻底消除 Android HttpsURLConnectionImpl delegate 反射失效导致 MKCOL/PROPFIND 被发成 GET 的问题。
 */
class WebDavClient(
    baseUrl: String,
    private val username: String,
    private val password: String,
    connectTimeoutMs: Int = 20_000,
    readTimeoutMs: Int = 180_000
) : RemoteStorageClient {

    private val normalizedBaseUrl: String = normalizeBaseUrl(baseUrl)

    private val authHeader: String? = if (username.isNotEmpty() || password.isNotEmpty()) {
        Credentials.basic(username, password, StandardCharsets.UTF_8)
    } else {
        null
    }

    private val httpClient: OkHttpClient = SharedHttpClient.newClient(
        connectTimeoutMs = connectTimeoutMs.toLong(),
        readTimeoutMs = readTimeoutMs.toLong(),
        writeTimeoutMs = readTimeoutMs.toLong(),
        followRedirects = true,
        retryOnConnectionFailure = true
    )

    override fun ensureDirectoryRecursive(relativeDir: String) {
        val segments = splitCleanSegments(relativeDir)
        var current = ""
        for (segment in segments) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            // 先试标准带尾斜杠 MKCOL /dir/
            val urlWithSlash = buildUrl(current, trailingSlash = true)
            var res = executeSimple(urlWithSlash, "MKCOL")

            // 兼容部分网盘（如某些 WebDAV 网关）对带尾斜杠 MKCOL 返回 404/400 的差异，自动尝试无尾斜杠
            if (res.code == 404 || res.code == 400) {
                val urlNoSlash = buildUrl(current, trailingSlash = false)
                val retryRes = executeSimple(urlNoSlash, "MKCOL")
                if (retryRes.code in 200..299 || retryRes.code == 405 || retryRes.code == 301 || retryRes.code == 302) {
                    res = retryRes
                } else if (retryRes.code != 404) {
                    res = retryRes
                }
            }

            if (res.code in 200..299 || res.code == 405 || res.code == 301 || res.code == 302) {
                continue
            }
            // 若 409/403 但目录其实已存在，做一次 PROPFIND Depth:0 确认，避免误报失败
            if (res.code == 409 || res.code == 403 || res.code == 404) {
                if (remoteExists(current, isDir = true)) {
                    continue
                }
            }

            val detail = if (res.bodyPreview.isNotEmpty()) " (${res.bodyPreview})" else ""
            when (res.code) {
                401 -> throw IOException("WebDAV 认证失败 (HTTP 401)，请检查用户名或 WebDAV 应用密码$detail")
                403 -> throw IOException("WebDAV 权限不足 (HTTP 403)，无法创建目录: /$current$detail")
                404 -> throw IOException("WebDAV MKCOL 失败 (HTTP 404): /$current$detail")
                409 -> throw IOException("WebDAV 目录创建冲突 (HTTP 409): /$current$detail")
                else -> if (res.code >= 400) {
                    throw IOException("WebDAV MKCOL 失败 (HTTP ${res.code}): /$current$detail")
                }
            }
        }
    }

    override fun uploadFile(localFile: File, remoteRelativePath: String, contentType: String): Int {
        require(localFile.exists() && localFile.isFile) { "待上传文件不存在: ${localFile.name}" }
        val url = buildUrl(remoteRelativePath, trailingSlash = false)
        val body = localFile.asRequestBody(contentType.toMediaType())
        val req = requestBuilder(url).put(body).build()

        httpClient.newCall(req).execute().use { response ->
            val code = response.code
            if (code !in 200..299) {
                val preview = previewBody(response.body?.string())
                val suffix = if (preview.isNotEmpty()) " ($preview)" else ""
                throw IOException("WebDAV PUT 失败 (HTTP $code): $remoteRelativePath$suffix")
            }
            return code
        }
    }

    fun uploadBytes(data: ByteArray, remoteRelativePath: String, contentType: String): Int {
        val url = buildUrl(remoteRelativePath, trailingSlash = false)
        val body = data.toRequestBody(contentType.toMediaType())
        val req = requestBuilder(url).put(body).build()

        httpClient.newCall(req).execute().use { response ->
            val code = response.code
            if (code !in 200..299) {
                val preview = previewBody(response.body?.string())
                val suffix = if (preview.isNotEmpty()) " ($preview)" else ""
                throw IOException("WebDAV PUT 探针失败 (HTTP $code)$suffix")
            }
            return code
        }
    }

    override fun getRemoteFileSize(remoteRelativePath: String): Long? {
        val url = buildUrl(remoteRelativePath, trailingSlash = false)

        // 1) HEAD
        runCatching {
            val headReq = requestBuilder(url).head().build()
            httpClient.newCall(headReq).execute().use { response ->
                if (response.isSuccessful) {
                    val headerLen = response.header("Content-Length")?.trim()?.toLongOrNull()
                    if (headerLen != null && headerLen >= 0L) return headerLen
                }
            }
        }

        // 2) PROPFIND Depth: 0
        val propXml = """<?xml version="1.0" encoding="utf-8" ?>
<D:propfind xmlns:D="DAV:">
  <D:prop><D:getcontentlength/></D:prop>
</D:propfind>"""
        val propBody = propXml.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val propReq = requestBuilder(url)
            .method("PROPFIND", propBody)
            .header("Depth", "0")
            .build()

        httpClient.newCall(propReq).execute().use { response ->
            if (response.isSuccessful || response.code == 207) {
                val xml = response.body?.string().orEmpty()
                return parseContentLengthFromPropfind(xml)
            }
        }
        return null
    }

    override fun deleteRemoteFile(remoteRelativePath: String): Boolean {
        val url = buildUrl(remoteRelativePath, trailingSlash = false)
        val res = executeSimple(url, "DELETE")
        return res.code in 200..299 || res.code == 404
    }

    /** 拉取远端文本文件（JSON/Markdown）；若不存在返回 null */
    fun downloadText(remoteRelativePath: String): String? {
        val url = buildUrl(remoteRelativePath, trailingSlash = false)
        val req = requestBuilder(url).get().build()
        httpClient.newCall(req).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) {
                throw IOException("WebDAV 下载文本失败 (HTTP ${response.code}): $remoteRelativePath")
            }
            return response.body?.string()
        }
    }

    /** 流式下载远端音频到本地临时文件（自动跟随重定向） */
    fun downloadFile(remoteRelativePath: String, targetFile: File) {
        val url = buildUrl(remoteRelativePath, trailingSlash = false)
        val req = requestBuilder(url).get().build()
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("WebDAV 下载失败 (HTTP ${response.code}): $remoteRelativePath")
            }
            val body = response.body ?: throw IOException("WebDAV 响应体为空: $remoteRelativePath")
            body.byteStream().use { input ->
                targetFile.outputStream().use { output -> input.copyTo(output, 32 * 1024) }
            }
        }
    }

    /** 上传文本文件（UTF-8）并可选 HEAD 二次字节校验 */
    fun uploadText(content: String, remoteRelativePath: String, contentType: String, verifySize: Boolean = true) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        uploadBytes(bytes, remoteRelativePath, contentType)
        if (verifySize) {
            val remoteSize = getRemoteFileSize(remoteRelativePath)
            if (remoteSize != null && remoteSize != bytes.size.toLong()) {
                throw IOException("WebDAV 文本校验不一致: 本地=${bytes.size}, 远端=$remoteSize")
            }
        }
    }

    /**
     * 列出远端某日归档目录下的所有音频切片（PROPFIND Depth: 1）。
     * 若远端目录尚不存在（404），返回空列表而不报错。
     */
    fun listRecordingsInDir(relativeDir: String): List<RemoteRecordingEntry> {
        val url = buildUrl(relativeDir, trailingSlash = true)
        val propXml = """<?xml version="1.0" encoding="utf-8" ?>
<D:propfind xmlns:D="DAV:">
  <D:prop>
    <D:resourcetype/>
    <D:displayname/>
    <D:getcontentlength/>
  </D:prop>
</D:propfind>"""
        val propBody = propXml.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val req = requestBuilder(url)
            .method("PROPFIND", propBody)
            .header("Depth", "1")
            .build()

        httpClient.newCall(req).execute().use { response ->
            if (response.code == 404) return emptyList()
            if (response.code == 401) {
                throw IOException("WebDAV 认证失败 (HTTP 401)，请检查用户名或 WebDAV 应用密码")
            }
            if (!response.isSuccessful && response.code != 207) {
                val preview = previewBody(response.body?.string())
                val suffix = if (preview.isNotEmpty()) " ($preview)" else ""
                throw IOException("读取远端目录失败 (HTTP ${response.code})$suffix")
            }
            val xml = response.body?.string().orEmpty()
            return parsePropfindDirectoryList(xml).map { item ->
                val relPath = joinPaths(relativeDir, item.fileName)
                RemoteRecordingEntry(
                    fileName = item.fileName,
                    sizeBytes = item.sizeBytes,
                    remoteRelativePath = relPath,
                    remoteUrl = buildUrl(relPath, trailingSlash = false)
                )
            }
        }
    }

    /**
     * 生成带 Basic Auth 拦截器的 OkHttpClient，直接供 Media3 ExoPlayer 流式预览 WebDAV 私有音频使用。
     */
    fun buildPlaybackOkHttpClient(): OkHttpClient {
        val builder = SharedHttpClient.base.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
        if (authHeader != null) {
            val headerVal = authHeader
            builder.addInterceptor { chain ->
                val orig = chain.request()
                val req = if (orig.header("Authorization") == null &&
                    (orig.url.scheme == "http" || orig.url.scheme == "https")
                ) {
                    orig.newBuilder()
                        .header("Authorization", headerVal)
                        .header("User-Agent", "AutoRecDAV/1.1.0 (ExoPlayer)")
                        .build()
                } else {
                    orig
                }
                chain.proceed(req)
            }
        }
        return builder.build()
    }

    fun runSelfTest(remoteBaseDir: String): String {
        val testDir = joinPaths(remoteBaseDir, ".autorecdav_test")
        val testFile = joinPaths(testDir, "probe_${System.currentTimeMillis()}.txt")
        val payload = "AutoRecDAV-WebDAV-SelfTest-${System.currentTimeMillis()}".toByteArray(StandardCharsets.UTF_8)

        ensureDirectoryRecursive(testDir)
        uploadBytes(payload, testFile, "text/plain; charset=utf-8")
        val remoteLen = getRemoteFileSize(testFile)
            ?: throw IOException("写入成功，但远端不支持 HEAD/PROPFIND 读取文件大小，可在设置中关闭“严格字节校验”")
        if (remoteLen != payload.size.toLong()) {
            throw IOException("字节校验不一致: 本地=${payload.size}, 远端=$remoteLen")
        }
        deleteRemoteFile(testFile)
        deleteRemoteFile(testDir)
        return "闭环自检通过：建目录 / 上传 / 字节校验 (${remoteLen} B) / 删除探针 全部成功"
    }

    private fun remoteExists(relativePath: String, isDir: Boolean): Boolean {
        val url = buildUrl(relativePath, trailingSlash = isDir)
        val propBody = """<?xml version="1.0" encoding="utf-8" ?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
            .toRequestBody("application/xml; charset=utf-8".toMediaType())
        val req = requestBuilder(url)
            .method("PROPFIND", propBody)
            .header("Depth", "0")
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { it.code in 200..299 || it.code == 207 }
        }.getOrDefault(false)
    }

    private data class SimpleResponse(val code: Int, val bodyPreview: String)

    private fun executeSimple(url: String, method: String): SimpleResponse {
        val req = requestBuilder(url).method(method, null).build()
        httpClient.newCall(req).execute().use { response ->
            val raw = if (response.code >= 400) response.body?.string() else null
            return SimpleResponse(response.code, previewBody(raw))
        }
    }

    private fun requestBuilder(url: String): Request.Builder {
        val b = Request.Builder()
            .url(url)
            .header("User-Agent", "AutoRecDAV/1.0.1 (Android)")
        if (authHeader != null) {
            b.header("Authorization", authHeader)
        }
        return b
    }

    private fun buildUrl(relativePath: String, trailingSlash: Boolean): String {
        val encodedSegments = splitCleanSegments(relativePath).joinToString("/") { encodePathSegment(it) }
        return if (encodedSegments.isEmpty()) {
            normalizedBaseUrl
        } else {
            val sep = if (trailingSlash) "/" else ""
            "$normalizedBaseUrl/$encodedSegments$sep"
        }
    }

    private fun previewBody(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(Regex("<[^>]+>"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
    }

    companion object {
        private val CONTENT_LENGTH_XML_PATTERN = Pattern.compile(
            "<(?:[a-zA-Z0-9_-]+:)?getcontentlength[^>]*>\\s*(\\d+)\\s*</(?:[a-zA-Z0-9_-]+:)?getcontentlength>",
            Pattern.CASE_INSENSITIVE
        )
        private val RESPONSE_BLOCK_PATTERN = Pattern.compile(
            "<(?:[a-zA-Z0-9_-]+:)?response[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?response>",
            Pattern.CASE_INSENSITIVE or Pattern.DOTALL
        )
        private val COLLECTION_TAG_PATTERN = Pattern.compile(
            "<(?:[a-zA-Z0-9_-]+:)?collection\\b",
            Pattern.CASE_INSENSITIVE
        )
        private val DISPLAY_NAME_PATTERN = Pattern.compile(
            "<(?:[a-zA-Z0-9_-]+:)?displayname[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?displayname>",
            Pattern.CASE_INSENSITIVE or Pattern.DOTALL
        )
        private val HREF_PATTERN = Pattern.compile(
            "<(?:[a-zA-Z0-9_-]+:)?href[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?href>",
            Pattern.CASE_INSENSITIVE or Pattern.DOTALL
        )

        data class ParsedDavFile(val fileName: String, val sizeBytes: Long)

        fun parsePropfindDirectoryList(xml: String): List<ParsedDavFile> {
            val out = mutableListOf<ParsedDavFile>()
            val seen = mutableSetOf<String>()
            val respMatcher = RESPONSE_BLOCK_PATTERN.matcher(xml)
            while (respMatcher.find()) {
                val block = respMatcher.group(1) ?: continue
                if (COLLECTION_TAG_PATTERN.matcher(block).find()) continue

                val size = parseContentLengthFromPropfind(block) ?: 0L
                val rawDisplay = DISPLAY_NAME_PATTERN.matcher(block).takeIf { it.find() }?.group(1)?.trim().orEmpty()
                val rawHref = HREF_PATTERN.matcher(block).takeIf { it.find() }?.group(1)?.trim().orEmpty()
                val hrefName = rawHref.trimEnd('/').substringAfterLast('/')
                    .let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }

                val fileName = when {
                    rawDisplay.startsWith("rec_") || rawDisplay.startsWith("call_") -> rawDisplay
                    hrefName.startsWith("rec_") || hrefName.startsWith("call_") -> hrefName
                    else -> rawDisplay.ifEmpty { hrefName }
                }.trim()

                if (fileName.isEmpty() || (!fileName.startsWith("rec_") && !fileName.startsWith("call_"))) continue
                if (size <= 0L) continue
                if (seen.add(fileName)) {
                    out.add(ParsedDavFile(fileName, size))
                }
            }
            return out.sortedBy { it.fileName }
        }

        fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            require(trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                "WebDAV 地址必须以 http:// 或 https:// 开头"
            }
            return trimmed
        }

        fun splitCleanSegments(path: String): List<String> {
            val normalized = path.replace('\\', '/')
            val result = mutableListOf<String>()
            for (part in normalized.split('/')) {
                val p = part.trim()
                if (p.isEmpty() || p == ".") continue
                if (p == "..") {
                    throw IllegalArgumentException("路径中不允许包含 '..': $path")
                }
                result.add(p)
            }
            return result
        }

        fun joinPaths(base: String, child: String): String {
            val combined = splitCleanSegments(base) + splitCleanSegments(child)
            return combined.joinToString("/")
        }

        fun encodePathSegment(segment: String): String {
            return URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

        fun buildBasicAuthHeader(user: String, pass: String): String {
            val token = Base64.getEncoder().encodeToString("$user:$pass".toByteArray(StandardCharsets.UTF_8))
            return "Basic $token"
        }

        fun parseContentLengthFromPropfind(xml: String): Long? {
            val matcher = CONTENT_LENGTH_XML_PATTERN.matcher(xml)
            return if (matcher.find()) matcher.group(1)?.toLongOrNull() else null
        }
    }
}
