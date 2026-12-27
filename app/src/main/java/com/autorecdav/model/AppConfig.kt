package com.autorecdav.model

enum class AudioProfile(
    val id: String,
    val label: String,
    val isOpus: Boolean,
    val extension: String,
    val sampleRate: Int,
    val bitRateBps: Int,
    val channels: Int
) {
    AAC_64_MONO(
        id = "aac_64_mono",
        label = "AAC 64kbps 单声道 (推荐 · 28.8MB/h)",
        isOpus = false,
        extension = "m4a",
        sampleRate = 48_000,
        bitRateBps = 64_000,
        channels = 1
    ),
    AAC_96_MONO(
        id = "aac_96_mono",
        label = "AAC 96kbps 单声道 (高保真 · 43.2MB/h)",
        isOpus = false,
        extension = "m4a",
        sampleRate = 48_000,
        bitRateBps = 96_000,
        channels = 1
    ),
    AAC_128_STEREO(
        id = "aac_128_stereo",
        label = "AAC 128kbps 立体声 (环境音 · 57.6MB/h)",
        isOpus = false,
        extension = "m4a",
        sampleRate = 48_000,
        bitRateBps = 128_000,
        channels = 2
    ),
    OPUS_48_MONO(
        id = "opus_48_mono",
        label = "Opus 48kbps 单声道 (省流清晰 · 21.6MB/h)",
        isOpus = true,
        extension = "ogg",
        sampleRate = 48_000,
        bitRateBps = 48_000,
        channels = 1
    );

    companion object {
        fun fromId(id: String?): AudioProfile =
            entries.firstOrNull { it.id == id } ?: AAC_64_MONO
    }
}

data class AppConfig(
    val webDavUrl: String = "",
    val username: String = "",
    val password: String = "",
    val remoteBaseDir: String = "/phone-rec",
    val profile: AudioProfile = AudioProfile.AAC_64_MONO,
    val chunkMinutes: Int = 30,
    val autoDeleteAfterUpload: Boolean = true,
    val strictVerifySize: Boolean = true,
    val wifiOnly: Boolean = false,
    val autoResumeAfterInterrupt: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val minFreeMbAlert: Int = 512,
    val captureInternalAudio: Boolean = false,
    val callRecTreeUri: String = "",
    val deleteOriginalCallRec: Boolean = false,
    val privacyScreenEnabled: Boolean = true,
    // === AI 纪要与双模检索（默认关闭，纯加法独立开关） ===
    val aiEnabled: Boolean = false,
    val asrAutoRun: Boolean = false,
    val aiAutoSyncSummary: Boolean = true,
    val asrApiBase: String = "https://api.siliconflow.cn/v1",
    val asrApiKey: String = "",
    val asrModel: String = "FunAudioLLM/SenseVoiceSmall",
    val asrCallModel: String = "XingChenAGI/XingChenASR-Diarize-V3.0",
    val llmApiBase: String = "",
    val llmApiKey: String = "",
    val llmModel: String = ""
) {
    val isWebDavConfigured: Boolean
        get() = webDavUrl.trim().isNotEmpty()

    val isAsrConfigured: Boolean
        get() = asrApiBase.trim().isNotEmpty() && asrModel.trim().isNotEmpty()

    val isLlmConfigured: Boolean
        get() = llmApiBase.trim().isNotEmpty() && llmModel.trim().isNotEmpty()

    /** 仅更新主界面拥有的字段，严格保留 AI 配置、通话目录授权与告警阈值等其余字段 */
    fun withMainUiSettings(
        webDavUrl: String,
        username: String,
        password: String,
        remoteBaseDir: String,
        profile: AudioProfile,
        chunkMinutes: Int,
        autoDeleteAfterUpload: Boolean,
        strictVerifySize: Boolean,
        wifiOnly: Boolean,
        autoResumeAfterInterrupt: Boolean,
        autoStartOnBoot: Boolean,
        captureInternalAudio: Boolean,
        deleteOriginalCallRec: Boolean,
        privacyScreenEnabled: Boolean = this.privacyScreenEnabled
    ): AppConfig = copy(
        webDavUrl = webDavUrl,
        username = username,
        password = password,
        remoteBaseDir = remoteBaseDir,
        profile = profile,
        chunkMinutes = chunkMinutes,
        autoDeleteAfterUpload = autoDeleteAfterUpload,
        strictVerifySize = strictVerifySize,
        wifiOnly = wifiOnly,
        autoResumeAfterInterrupt = autoResumeAfterInterrupt,
        autoStartOnBoot = autoStartOnBoot,
        captureInternalAudio = captureInternalAudio,
        deleteOriginalCallRec = deleteOriginalCallRec,
        privacyScreenEnabled = privacyScreenEnabled
    )
}

data class AppStats(
    val uploadedCount: Int = 0,
    val uploadedBytes: Long = 0L,
    val deletedCount: Int = 0,
    val lastUploadTimeMs: Long = 0L,
    val lastError: String = "",
    val totalRecordedSec: Long = 0L
)

data class ServiceSnapshot(
    val isRunning: Boolean = false,
    val isRecordingNow: Boolean = false,
    val activeProfileLabel: String = AudioProfile.AAC_64_MONO.label,
    val currentChunkName: String = "",
    val currentChunkStartMs: Long = 0L,
    val currentChunkElapsedSec: Long = 0L,
    val currentChunkTargetSec: Long = 1800L,
    val sessionCompletedSec: Long = 0L,
    val sessionRecordedSec: Long = 0L,
    val isUploading: Boolean = false,
    val queueCount: Int = 0,
    val queueBytes: Long = 0L,
    val freeSpaceBytes: Long = 0L,
    val diskAlert: Boolean = false,
    val statusText: String = "已停止"
)
