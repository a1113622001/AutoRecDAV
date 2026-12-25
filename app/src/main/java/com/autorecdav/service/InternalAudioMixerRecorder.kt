package com.autorecdav.service

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 原生双轨混音内录引擎（Android 10+ / API 29+）：
 * 同时采集「麦克风 (MIC)」+「手机内部播放音 (AudioPlaybackCapture)」，
 * 软限幅防削波混音后由 MediaCodec (AAC-LC) + MediaMuxer 编码为标准 .m4a 文件。
 *
 * 注：Android 系统框架强制排除 USAGE_VOICE_COMMUNICATION 及声明 allowAudioPlaybackCapture=false 的应用，
 * 通话双向录音请配合系统自带通话录音目录自动收口功能使用。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class InternalAudioMixerRecorder(
    private val mediaProjection: MediaProjection,
    private val outputFile: File,
    private val sampleRate: Int = 48_000,
    private val bitRateBps: Int = 64_000,
    private val onError: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null

    private var micRecord: AudioRecord? = null
    private var playbackRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null

    @SuppressLint("MissingPermission")
    fun start() {
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(FRAMES_PER_CHUNK * 4)
        val bufferSize = minBuf * 2

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val playbackFormat = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .build()

        playbackRecord = AudioRecord.Builder()
            .setAudioFormat(playbackFormat)
            .setBufferSizeInBytes(bufferSize)
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .build()

        micRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(playbackFormat)
            .setBufferSizeInBytes(bufferSize)
            .build()

        if (playbackRecord?.state != AudioRecord.STATE_INITIALIZED || micRecord?.state != AudioRecord.STATE_INITIALIZED) {
            releaseAll()
            throw IllegalStateException("AudioRecord 初始化失败（内音或麦克风不可用）")
        }

        val mediaFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES_PER_CHUNK * 4)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        encoder.configure(mediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        codec = encoder

        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        running.set(true)
        playbackRecord?.startRecording()
        micRecord?.startRecording()

        workerThread = Thread({ runEncodingLoop() }, "AutoRecMixerLoop").apply { start() }
    }

    fun stopAndRelease() {
        running.set(false)
        try {
            workerThread?.join(3_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        workerThread = null
        releaseAll()
    }

    private fun runEncodingLoop() {
        val micBuf = ShortArray(FRAMES_PER_CHUNK)
        val playBuf = ShortArray(FRAMES_PER_CHUNK)
        val mixedShorts = ShortArray(FRAMES_PER_CHUNK)
        val mixedBytes = ByteArray(FRAMES_PER_CHUNK * 2)
        val bufferInfo = MediaCodec.BufferInfo()
        var muxerStarted = false
        var trackIndex = -1
        var totalFramesWritten = 0L

        try {
            while (running.get()) {
                val micRead = micRecord?.read(micBuf, 0, FRAMES_PER_CHUNK, AudioRecord.READ_BLOCKING) ?: 0
                val playRead = playbackRecord?.read(playBuf, 0, FRAMES_PER_CHUNK, AudioRecord.READ_NON_BLOCKING) ?: 0

                val count = micRead.coerceAtLeast(playRead).coerceAtLeast(0)
                if (count <= 0) {
                    Thread.sleep(5L)
                    continue
                }

                mixPcm16(
                    mic = micBuf,
                    micCount = micRead.coerceAtLeast(0),
                    internal = playBuf,
                    internalCount = playRead.coerceAtLeast(0),
                    outSamples = mixedShorts,
                    outBytes = mixedBytes,
                    count = count
                )

                val encoder = codec ?: break
                val inIdx = encoder.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val byteCount = count * 2
                        inBuf.put(mixedBytes, 0, byteCount)
                        val ptsUs = (totalFramesWritten * 1_000_000L) / sampleRate
                        encoder.queueInputBuffer(inIdx, 0, byteCount, ptsUs, 0)
                        totalFramesWritten += count
                    }
                }

                val muxResult = drainEncoder(encoder, bufferInfo, muxerStarted, trackIndex)
                muxerStarted = muxResult.first
                trackIndex = muxResult.second
            }

            // 发送 EOS 刷出最后几帧音频
            val encoder = codec
            if (encoder != null) {
                val inIdx = encoder.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val ptsUs = (totalFramesWritten * 1_000_000L) / sampleRate
                    encoder.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drainEncoder(encoder, bufferInfo, muxerStarted, trackIndex, waitForEos = true)
            }
        } catch (e: Exception) {
            onError(e.message ?: e.javaClass.simpleName)
        } finally {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        initialStarted: Boolean,
        initialTrackIndex: Int,
        waitForEos: Boolean = false
    ): Pair<Boolean, Int> {
        var muxerStarted = initialStarted
        var trackIndex = initialTrackIndex
        val timeoutUs = if (waitForEos) 10_000L else 0L
        var attempts = 0

        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitForEos || ++attempts >= 15) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer?.addTrack(encoder.outputFormat) ?: -1
                        if (trackIndex >= 0) {
                            muxer?.start()
                            muxerStarted = true
                        }
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null && muxerStarted && trackIndex >= 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        bufferInfo.size > 0
                    ) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        muxer?.writeSampleData(trackIndex, outBuf, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
        return muxerStarted to trackIndex
    }

    private fun releaseAll() {
        runCatching { micRecord?.stop() }
        runCatching { micRecord?.release() }
        micRecord = null

        runCatching { playbackRecord?.stop() }
        runCatching { playbackRecord?.release() }
        playbackRecord = null

        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null

        runCatching { muxer?.release() }
        muxer = null
    }

    companion object {
        private const val FRAMES_PER_CHUNK = 1024

        /**
         * 双轨 16-bit PCM 软限幅防爆音混音（纯 JVM 可单测）。
         */
        internal fun mixPcm16(
            mic: ShortArray,
            micCount: Int,
            internal: ShortArray,
            internalCount: Int,
            outSamples: ShortArray,
            outBytes: ByteArray,
            count: Int
        ) {
            for (i in 0 until count) {
                val m = if (i < micCount) mic[i].toInt() else 0
                val p = if (i < internalCount) internal[i].toInt() else 0
                // 简单相加后限幅到 16-bit 有符号整数区间，保持人声与媒体音清晰
                val sum = (m + p).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val s = sum.toShort()
                outSamples[i] = s
                outBytes[i * 2] = (sum and 0xFF).toByte()
                outBytes[i * 2 + 1] = ((sum ushr 8) and 0xFF).toByte()
            }
        }
    }
}
