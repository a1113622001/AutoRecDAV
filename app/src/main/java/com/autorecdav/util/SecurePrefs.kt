package com.autorecdav.util

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.autorecdav.model.AppConfig
import com.autorecdav.model.AppStats
import com.autorecdav.model.AudioProfile
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 配置与统计存储：WebDAV 密码使用 Android Keystore AES-256-GCM 加密后保存。
 */
class SecurePrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadConfig(): AppConfig {
        cachedConfig?.let { return it }
        synchronized(CONFIG_LOCK) {
            cachedConfig?.let { return it }
            val rawPwd = prefs.getString(KEY_PASSWORD_ENC, "") ?: ""
            val decodedPwd = if (rawPwd.isNotEmpty()) decrypt(rawPwd) else ""
            val rawAsrKey = prefs.getString(KEY_ASR_KEY_ENC, "") ?: ""
            val decodedAsrKey = if (rawAsrKey.isNotEmpty()) decrypt(rawAsrKey) else ""
            val rawLlmKey = prefs.getString(KEY_LLM_KEY_ENC, "") ?: ""
            val decodedLlmKey = if (rawLlmKey.isNotEmpty()) decrypt(rawLlmKey) else ""
            val cfg = AppConfig(
                webDavUrl = prefs.getString(KEY_URL, "") ?: "",
                username = prefs.getString(KEY_USERNAME, "") ?: "",
                password = decodedPwd,
                remoteBaseDir = prefs.getString(KEY_REMOTE_DIR, "/phone-rec") ?: "/phone-rec",
                profile = AudioProfile.fromId(prefs.getString(KEY_PROFILE, AudioProfile.AAC_64_MONO.id)),
                chunkMinutes = prefs.getInt(KEY_CHUNK_MINUTES, 30).coerceIn(1, 120),
                autoDeleteAfterUpload = prefs.getBoolean(KEY_AUTO_DELETE, true),
                strictVerifySize = prefs.getBoolean(KEY_STRICT_VERIFY, true),
                wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, false),
                autoResumeAfterInterrupt = prefs.getBoolean(KEY_AUTO_RESUME, true),
                autoStartOnBoot = prefs.getBoolean(KEY_AUTO_START_BOOT, false),
                minFreeMbAlert = prefs.getInt(KEY_MIN_FREE_MB, 512).coerceAtLeast(100),
                captureInternalAudio = prefs.getBoolean(KEY_CAPTURE_INTERNAL, false),
                callRecTreeUri = prefs.getString(KEY_CALL_REC_TREE_URI, "") ?: "",
                deleteOriginalCallRec = prefs.getBoolean(KEY_DELETE_ORIG_CALL, false),
                privacyScreenEnabled = prefs.getBoolean(KEY_PRIVACY_SCREEN, true),
                aiEnabled = prefs.getBoolean(KEY_AI_ENABLED, false),
                asrAutoRun = prefs.getBoolean(KEY_ASR_AUTO_RUN, false),
                aiAutoSyncSummary = prefs.getBoolean(KEY_AI_AUTO_SYNC, true),
                asrApiBase = prefs.getString(KEY_ASR_BASE, "https://api.siliconflow.cn/v1") ?: "https://api.siliconflow.cn/v1",
                asrApiKey = decodedAsrKey,
                asrModel = prefs.getString(KEY_ASR_MODEL, "FunAudioLLM/SenseVoiceSmall") ?: "FunAudioLLM/SenseVoiceSmall",
                asrCallModel = prefs.getString(KEY_ASR_CALL_MODEL, "XingChenAGI/XingChenASR-Diarize-V3.0") ?: "XingChenAGI/XingChenASR-Diarize-V3.0",
                llmApiBase = prefs.getString(KEY_LLM_BASE, "") ?: "",
                llmApiKey = decodedLlmKey,
                llmModel = prefs.getString(KEY_LLM_MODEL, "") ?: ""
            )
            cachedConfig = cfg
            return cfg
        }
    }

    /** 轻量读取隐私屏开关（不触发 Android Keystore 解密） */
    fun loadPrivacyScreenEnabledFast(): Boolean = prefs.getBoolean(KEY_PRIVACY_SCREEN, true)

    /** 轻量读取 AI 开关（不触发 Android Keystore 解密） */
    fun loadAiEnabledFast(): Boolean = prefs.getBoolean(KEY_AI_ENABLED, false)

    /** 轻量读取切片时长（不触发 Android Keystore 解密） */
    fun loadChunkMinutesFast(): Int {
        return prefs.getInt(KEY_CHUNK_MINUTES, 30).coerceIn(1, 120)
    }

    /** 轻量读取空间告警阈值（不触发 Android Keystore 解密） */
    fun loadMinFreeMbAlertFast(): Int {
        return prefs.getInt(KEY_MIN_FREE_MB, 512).coerceAtLeast(100)
    }

    fun saveConfig(config: AppConfig) {
        synchronized(CONFIG_LOCK) {
            val sanitized = config.copy(
                webDavUrl = config.webDavUrl.trim(),
                username = config.username.trim(),
                remoteBaseDir = config.remoteBaseDir.trim().ifEmpty { "/phone-rec" },
                chunkMinutes = config.chunkMinutes.coerceIn(1, 120),
                minFreeMbAlert = config.minFreeMbAlert.coerceAtLeast(100),
                callRecTreeUri = config.callRecTreeUri.trim(),
                asrApiBase = config.asrApiBase.trim().trimEnd('/'),
                asrModel = config.asrModel.trim(),
                asrCallModel = config.asrCallModel.trim(),
                llmApiBase = config.llmApiBase.trim().trimEnd('/'),
                llmModel = config.llmModel.trim()
            )
            val encryptedPwd = if (sanitized.password.isNotEmpty()) encrypt(sanitized.password) else ""
            val encryptedAsrKey = if (sanitized.asrApiKey.isNotEmpty()) encrypt(sanitized.asrApiKey) else ""
            val encryptedLlmKey = if (sanitized.llmApiKey.isNotEmpty()) encrypt(sanitized.llmApiKey) else ""
            prefs.edit()
                .putString(KEY_URL, sanitized.webDavUrl)
                .putString(KEY_USERNAME, sanitized.username)
                .putString(KEY_PASSWORD_ENC, encryptedPwd)
                .putString(KEY_REMOTE_DIR, sanitized.remoteBaseDir)
                .putString(KEY_PROFILE, sanitized.profile.id)
                .putInt(KEY_CHUNK_MINUTES, sanitized.chunkMinutes)
                .putBoolean(KEY_AUTO_DELETE, sanitized.autoDeleteAfterUpload)
                .putBoolean(KEY_STRICT_VERIFY, sanitized.strictVerifySize)
                .putBoolean(KEY_WIFI_ONLY, sanitized.wifiOnly)
                .putBoolean(KEY_AUTO_RESUME, sanitized.autoResumeAfterInterrupt)
                .putBoolean(KEY_AUTO_START_BOOT, sanitized.autoStartOnBoot)
                .putInt(KEY_MIN_FREE_MB, sanitized.minFreeMbAlert)
                .putBoolean(KEY_CAPTURE_INTERNAL, sanitized.captureInternalAudio)
                .putString(KEY_CALL_REC_TREE_URI, sanitized.callRecTreeUri)
                .putBoolean(KEY_DELETE_ORIG_CALL, sanitized.deleteOriginalCallRec)
                .putBoolean(KEY_PRIVACY_SCREEN, sanitized.privacyScreenEnabled)
                .putBoolean(KEY_AI_ENABLED, sanitized.aiEnabled)
                .putBoolean(KEY_ASR_AUTO_RUN, sanitized.asrAutoRun)
                .putBoolean(KEY_AI_AUTO_SYNC, sanitized.aiAutoSyncSummary)
                .putString(KEY_ASR_BASE, sanitized.asrApiBase)
                .putString(KEY_ASR_KEY_ENC, encryptedAsrKey)
                .putString(KEY_ASR_MODEL, sanitized.asrModel)
                .putString(KEY_ASR_CALL_MODEL, sanitized.asrCallModel)
                .putString(KEY_LLM_BASE, sanitized.llmApiBase)
                .putString(KEY_LLM_KEY_ENC, encryptedLlmKey)
                .putString(KEY_LLM_MODEL, sanitized.llmModel)
                .apply()
            cachedConfig = sanitized
        }
    }

    fun loadImportedCallFingerprints(): Set<String> {
        val raw = prefs.getString(KEY_IMPORTED_CALL_FPS, "") ?: ""
        if (raw.isEmpty()) return emptySet()
        return raw.split('\n').filter { it.isNotBlank() }.toSet()
    }

    fun saveImportedCallFingerprints(fps: Set<String>) {
        // 仅保留最近 500 条指纹防 SharedPreferences 膨胀
        val trimmed = fps.toList().takeLast(500).joinToString("\n")
        prefs.edit().putString(KEY_IMPORTED_CALL_FPS, trimmed).apply()
    }

    fun loadStats(): AppStats = AppStats(
        uploadedCount = prefs.getInt(KEY_STAT_UPLOADED_COUNT, 0),
        uploadedBytes = prefs.getLong(KEY_STAT_UPLOADED_BYTES, 0L),
        deletedCount = prefs.getInt(KEY_STAT_DELETED_COUNT, 0),
        lastUploadTimeMs = prefs.getLong(KEY_STAT_LAST_UPLOAD_MS, 0L),
        lastError = prefs.getString(KEY_STAT_LAST_ERROR, "") ?: "",
        totalRecordedSec = prefs.getLong(KEY_STAT_TOTAL_RECORDED_SEC, 0L)
    )

    fun recordUploadSuccess(bytes: Long, deleted: Boolean) {
        val cur = loadStats()
        prefs.edit()
            .putInt(KEY_STAT_UPLOADED_COUNT, cur.uploadedCount + 1)
            .putLong(KEY_STAT_UPLOADED_BYTES, cur.uploadedBytes + bytes)
            .putInt(KEY_STAT_DELETED_COUNT, cur.deletedCount + if (deleted) 1 else 0)
            .putLong(KEY_STAT_LAST_UPLOAD_MS, System.currentTimeMillis())
            .putString(KEY_STAT_LAST_ERROR, "")
            .apply()
    }

    fun recordRecordedDuration(seconds: Long) {
        val delta = seconds.coerceAtLeast(0L)
        if (delta == 0L) return
        val cur = prefs.getLong(KEY_STAT_TOTAL_RECORDED_SEC, 0L)
        prefs.edit()
            .putLong(KEY_STAT_TOTAL_RECORDED_SEC, cur + delta)
            .apply()
    }

    fun recordError(message: String) {
        prefs.edit()
            .putString(KEY_STAT_LAST_ERROR, message.take(240))
            .apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
            val ivB64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val ctB64 = Base64.encodeToString(ct, Base64.NO_WRAP)
            "v1:$ivB64:$ctB64"
        } catch (_: Exception) {
            // 极少数魔改 ROM Keystore 异常时的私有目录降级
            "raw:${Base64.encodeToString(plain.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)}"
        }
    }

    private fun decrypt(stored: String): String {
        return try {
            when {
                stored.startsWith("v1:") -> {
                    val parts = stored.split(":")
                    if (parts.size != 3) return ""
                    val iv = Base64.decode(parts[1], Base64.NO_WRAP)
                    val ct = Base64.decode(parts[2], Base64.NO_WRAP)
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                    String(cipher.doFinal(ct), StandardCharsets.UTF_8)
                }
                stored.startsWith("raw:") -> {
                    String(Base64.decode(stored.removePrefix("raw:"), Base64.NO_WRAP), StandardCharsets.UTF_8)
                }
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        private val CONFIG_LOCK = Any()

        @Volatile
        private var cachedConfig: AppConfig? = null

        private const val PREFS_NAME = "autorecdav_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "autorecdav_pwd_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private const val KEY_URL = "webdav_url"
        private const val KEY_USERNAME = "webdav_user"
        private const val KEY_PASSWORD_ENC = "webdav_pass_enc"
        private const val KEY_REMOTE_DIR = "webdav_remote_dir"
        private const val KEY_PROFILE = "audio_profile"
        private const val KEY_CHUNK_MINUTES = "chunk_minutes"
        private const val KEY_AUTO_DELETE = "auto_delete"
        private const val KEY_STRICT_VERIFY = "strict_verify"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_AUTO_RESUME = "auto_resume"
        private const val KEY_AUTO_START_BOOT = "auto_start_boot"
        private const val KEY_MIN_FREE_MB = "min_free_mb"
        private const val KEY_CAPTURE_INTERNAL = "capture_internal_audio"
        private const val KEY_CALL_REC_TREE_URI = "call_rec_tree_uri"
        private const val KEY_DELETE_ORIG_CALL = "delete_orig_call_rec"
        private const val KEY_PRIVACY_SCREEN = "privacy_screen_enabled"
        private const val KEY_IMPORTED_CALL_FPS = "imported_call_fps"
        private const val KEY_AI_ENABLED = "ai_enabled"
        private const val KEY_ASR_AUTO_RUN = "ai_asr_auto_run"
        private const val KEY_AI_AUTO_SYNC = "ai_auto_sync_summary"
        private const val KEY_ASR_BASE = "ai_asr_base"
        private const val KEY_ASR_KEY_ENC = "ai_asr_key_enc"
        private const val KEY_ASR_MODEL = "ai_asr_model"
        private const val KEY_ASR_CALL_MODEL = "ai_asr_call_model"
        private const val KEY_LLM_BASE = "ai_llm_base"
        private const val KEY_LLM_KEY_ENC = "ai_llm_key_enc"
        private const val KEY_LLM_MODEL = "ai_llm_model"

        private const val KEY_STAT_UPLOADED_COUNT = "stat_uploaded_count"
        private const val KEY_STAT_UPLOADED_BYTES = "stat_uploaded_bytes"
        private const val KEY_STAT_DELETED_COUNT = "stat_deleted_count"
        private const val KEY_STAT_LAST_UPLOAD_MS = "stat_last_upload_ms"
        private const val KEY_STAT_LAST_ERROR = "stat_last_error"
        private const val KEY_STAT_TOTAL_RECORDED_SEC = "stat_total_recorded_sec"
    }
}
