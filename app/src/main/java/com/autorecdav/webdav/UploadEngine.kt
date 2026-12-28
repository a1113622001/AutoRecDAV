package com.autorecdav.webdav

import com.autorecdav.util.FormatUtils
import java.io.File
import java.io.IOException

data class UploadFileResult(
    val fileName: String,
    val bytes: Long,
    val uploaded: Boolean,
    val verified: Boolean,
    val deletedLocal: Boolean,
    val error: String = ""
)

data class QueueSyncResult(
    val succeeded: Int = 0,
    val deleted: Int = 0,
    val failed: Int = 0,
    val uploadedBytes: Long = 0L,
    val lastError: String = ""
)

/**
 * 队列同步与安全删除状态机（纯 JVM 可单测）：
 * 1. 按文件名提取 YYYY/MM/DD 远端归档路径
 * 2. 递归 MKCOL 建目录
 * 3. 流式 PUT 上传
 * 4. 若启用严格校验：必须 HEAD/PROPFIND 返回远端字节数 == 本地字节数
 * 5. 仅在上传+校验全部通过，且用户开启 autoDeleteAfterUpload 时，才删除本地文件
 */
class UploadEngine(
    private val client: RemoteStorageClient,
    private val remoteBaseDir: String,
    private val autoDeleteAfterUpload: Boolean,
    private val strictVerifySize: Boolean,
    private val minValidBytes: Long = 1024L,
    private val logger: (String) -> Unit = {},
    private val onVerifiedLocalFile: ((File) -> Unit)? = null,
    private val onFileSuccess: (UploadFileResult) -> Unit = {}
) {

    fun syncQueue(queueDir: File): QueueSyncResult {
        if (!queueDir.exists()) return QueueSyncResult()
        val files = queueDir.listFiles { f ->
            f.isFile && FormatUtils.isManagedAudioFileName(f.name)
        }?.sortedBy { it.name } ?: return QueueSyncResult()

        if (files.isEmpty()) return QueueSyncResult()

        var succeeded = 0
        var deleted = 0
        var failed = 0
        var totalBytes = 0L
        var lastError = ""
        val ensuredDirs = mutableSetOf<String>()

        for (file in files) {
            val result = processSingleFile(file, ensuredDirs)
            if (result.uploaded) {
                succeeded++
                totalBytes += result.bytes
                if (result.deletedLocal) deleted++
                onFileSuccess(result)
            } else {
                failed++
                lastError = result.error
                // 单文件失败立即中止本轮，避免断网时连续超时刷屏
                break
            }
        }
        return QueueSyncResult(
            succeeded = succeeded,
            deleted = deleted,
            failed = failed,
            uploadedBytes = totalBytes,
            lastError = lastError
        )
    }

    internal fun processSingleFile(
        file: File,
        ensuredDirs: MutableSet<String> = mutableSetOf()
    ): UploadFileResult {
        val localName = FormatUtils.sanitizeSingleFileName(file.name)
        val localSize = file.length()
        if (localSize < minValidBytes) {
            logger("丢弃过小无效切片: $localName (${localSize} B)")
            val removed = file.delete()
            return UploadFileResult(localName, localSize, uploaded = false, verified = false, deletedLocal = removed, error = "文件过小已跳过")
        }

        val dateSubDir = FormatUtils.extractArchiveDatePath(localName, file.lastModified())
        val remoteDir = WebDavClient.joinPaths(remoteBaseDir, dateSubDir)
        val remotePath = WebDavClient.joinPaths(remoteDir, localName)
        val mime = guessMimeType(localName)

        return try {
            if (ensuredDirs.add(remoteDir)) {
                client.ensureDirectoryRecursive(remoteDir)
            }

            logger("开始上传: $localName (${FormatUtils.formatBytes(localSize)}) -> /$remotePath")
            client.uploadFile(file, remotePath, mime)

            val verified = if (strictVerifySize) {
                val remoteSize = client.getRemoteFileSize(remotePath)
                    ?: throw IOException("校验失败：无法获取远端文件大小 (/$remotePath)")
                if (remoteSize != localSize) {
                    throw IOException("校验失败：字节数不一致 本地=$localSize 远端=$remoteSize")
                }
                true
            } else {
                true
            }

            // 在可选删本地之前回调给异步转写缓存暂存，避免上传完成后又从 WebDAV 下载回来
            val verifiedHook = onVerifiedLocalFile
            if (verified && verifiedHook != null) {
                runCatching { verifiedHook.invoke(file) }
                    .onFailure { logger("警告：暂存本地转写副本失败: $localName | ${it.message}") }
            }

            val deletedLocal = if (autoDeleteAfterUpload && verified) {
                val ok = file.delete()
                if (ok) {
                    logger("校验一致，已自动删除本地: $localName")
                } else {
                    logger("警告：上传成功但本地删除失败: $localName")
                }
                ok
            } else {
                logger("上传成功（按设置保留本地）: $localName")
                false
            }

            UploadFileResult(
                fileName = localName,
                bytes = localSize,
                uploaded = true,
                verified = verified,
                deletedLocal = deletedLocal
            )
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            logger("上传失败，已保留本地: $localName | $msg")
            UploadFileResult(
                fileName = localName,
                bytes = localSize,
                uploaded = false,
                verified = false,
                deletedLocal = false,
                error = msg
            )
        }
    }

    private fun guessMimeType(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "m4a", "mp4" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "amr" -> "audio/amr"
            "ogg", "opus" -> "audio/ogg"
            "mkv", "webm" -> "audio/webm"
            else -> "application/octet-stream"
        }
    }
}
