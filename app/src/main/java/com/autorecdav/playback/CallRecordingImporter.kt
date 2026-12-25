package com.autorecdav.playback

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.autorecdav.util.AppLogger
import com.autorecdav.util.FormatUtils
import com.autorecdav.util.SecurePrefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

/**
 * 通过 Android 官方 SAF (ACTION_OPEN_DOCUMENT_TREE) 单次持久化授权，
 * 自动扫描系统自带通话录音目录（如小米 HyperOS / MIUI 的 MIUI/sound_recorder/call_rec），
 * 将已完成的通话录音收口入 queue/，统一上传 WebDAV、校验删本地并汇入 24h 时间轴。
 */
object CallRecordingImporter {
    private val SUPPORTED_EXTS = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "amr", "flac")
    private val COMPACT_TS_PATTERN = Pattern.compile("(20\\d{2})(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])[_-]?([01]\\d|2[0-3])([0-5]\\d)([0-5]\\d)")
    private const val STABLE_AGE_MS = 15_000L
    private const val MIN_FILE_BYTES = 1024L

    fun scanAndEnqueue(
        context: Context,
        prefs: SecurePrefs,
        queueDir: File
    ): Int {
        val cfg = prefs.loadConfig()
        val uriStr = cfg.callRecTreeUri
        if (uriStr.isBlank()) return 0

        val treeUri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return 0
        val childrenUri = runCatching {
            DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
        }.getOrNull() ?: return 0

        val importedSet = prefs.loadImportedCallFingerprints().toMutableSet()
        val now = System.currentTimeMillis()
        var importedCount = 0

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )

        val cursor = runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)
        }.getOrNull() ?: return 0

        cursor.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val displayName = c.getString(1) ?: continue
                val size = c.getLong(2)
                val lastMod = c.getLong(3)
                val mime = c.getString(4).orEmpty()

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in SUPPORTED_EXTS) continue
                if (size < MIN_FILE_BYTES) continue
                // 跳过刚写入或仍在通话中的录音
                if (lastMod > 0L && now - lastMod < STABLE_AGE_MS) continue

                val fingerprint = "$displayName|$size|$lastMod"
                if (fingerprint in importedSet) continue

                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val tsMs = parseTimestampFromCallFileName(displayName) ?: lastMod.takeIf { it > 0L } ?: now
                val targetName = buildUniqueCallFileName(queueDir, ext, tsMs)
                val targetFile = File(queueDir, targetName)
                val tempFile = File(queueDir, "$targetName.tmp")

                val copiedOk = runCatching {
                    context.contentResolver.openInputStream(docUri)?.use { input ->
                        tempFile.outputStream().use { output -> input.copyTo(output, 32 * 1024) }
                    }
                    tempFile.exists() && tempFile.length() == size
                }.getOrDefault(false)

                if (!copiedOk) {
                    runCatching { tempFile.delete() }
                    AppLogger.log("CALL", "拷贝通话录音未完整完成，跳过待重试: $displayName")
                    continue
                }

                if (!tempFile.renameTo(targetFile)) {
                    runCatching {
                        tempFile.copyTo(targetFile, overwrite = true)
                        tempFile.delete()
                    }
                }

                importedSet.add(fingerprint)
                importedCount++
                AppLogger.log("CALL", "已收口系统通话录音: $displayName -> $targetName (${FormatUtils.formatBytes(size)})")

                if (cfg.deleteOriginalCallRec) {
                    val deleted = runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, docUri)
                    }.getOrDefault(false)
                    if (deleted) {
                        AppLogger.log("CALL", "已清理系统原通话录音: $displayName")
                    }
                }
            }
        }

        if (importedCount > 0) {
            prefs.saveImportedCallFingerprints(importedSet)
        }
        return importedCount
    }

    internal fun parseTimestampFromCallFileName(fileName: String): Long? {
        val m = COMPACT_TS_PATTERN.matcher(fileName)
        if (!m.find()) return null
        val stamp = "${m.group(1)}${m.group(2)}${m.group(3)}_${m.group(4)}${m.group(5)}${m.group(6)}"
        return runCatching {
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(stamp)?.time
        }.getOrNull()
    }

    private fun buildUniqueCallFileName(dir: File, ext: String, tsMs: Long): String {
        val safeExt = ext.lowercase(Locale.US).replace(Regex("[^a-z0-9]"), "").ifEmpty { "mp3" }
        val base = "call_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(tsMs))
        var candidate = "$base.$safeExt"
        var seq = 1
        while (File(dir, candidate).exists()) {
            candidate = "${base}_${seq}.$safeExt"
            seq++
        }
        return candidate
    }
}
