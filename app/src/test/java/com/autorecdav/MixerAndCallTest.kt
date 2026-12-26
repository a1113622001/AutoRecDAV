package com.autorecdav

import android.media.AudioManager
import com.autorecdav.playback.CallRecordingImporter
import com.autorecdav.playback.RecordingSource
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.service.InternalAudioMixerRecorder
import com.autorecdav.service.RecordingService
import com.autorecdav.util.FormatUtils
import com.autorecdav.webdav.WebDavClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MixerAndCallTest {

    @Test
    fun mixPcm16_clampsOverflowAndPreservesLittleEndian() {
        val mic = shortArrayOf(30000, -30000, 1000, 0)
        val internal = shortArrayOf(10000, -10000, -500, 2000)
        val outSamples = ShortArray(4)
        val outBytes = ByteArray(8)

        InternalAudioMixerRecorder.mixPcm16(mic, 4, internal, 4, outSamples, outBytes, 4)

        assertEquals(Short.MAX_VALUE, outSamples[0])
        assertEquals(Short.MIN_VALUE, outSamples[1])
        assertEquals(500.toShort(), outSamples[2])
        assertEquals(2000.toShort(), outSamples[3])
        // 验证小端序编码
        assertEquals(0xF4.toByte(), outBytes[4])
        assertEquals(0x01.toByte(), outBytes[5])
    }

    @Test
    fun parseCallFileName_handlesXiaomiFormat() {
        val ts = CallRecordingImporter.parseTimestampFromCallFileName("通话录音@10086(10086)_20261225203015.mp3")
        assertNotNull(ts)
        val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ts!!))
        assertEquals("2026-12-25 20:30:15", formatted)
    }

    @Test
    fun callPrefixSupportedInFormatUtilsTimelineAndWebDav() {
        assertTrue(FormatUtils.isManagedAudioFileName("call_20261225_203015.mp3"))
        assertTrue(FormatUtils.isManagedAudioFileName("call_20261225_203015_1.m4a"))
        assertFalse(FormatUtils.isManagedAudioFileName("call_20261225_203015.mp3.tmp"))

        assertEquals("2026/12/25", FormatUtils.extractArchiveDatePath("call_20261225_203015.mp3", 0L))
        assertEquals(20 * 3600 + 30 * 60 + 15.0, TimelinePlanner.parseStartSecOfDay("call_20261225_203015.mp3")!!, 0.001)
        assertEquals(20 * 3600 + 30 * 60 + 15.0, TimelinePlanner.parseStartSecOfDay("call_20261225_203015_2.mp3")!!, 0.001)

        val xml = """<D:multistatus xmlns:D="DAV:">
<D:response>
  <D:href>/webdav/phone-rec/2026/12/25/call_20261225_203015.mp3</D:href>
  <D:propstat><D:prop>
    <D:resourcetype></D:resourcetype>
    <D:getcontentlength>320000</D:getcontentlength>
    <D:displayname>call_20261225_203015.mp3</D:displayname>
  </D:prop></D:propstat>
</D:response></D:multistatus>"""
        val parsed = WebDavClient.parsePropfindDirectoryList(xml)
        assertEquals(1, parsed.size)
        assertEquals("call_20261225_203015.mp3", parsed[0].fileName)
    }

    @Test
    fun shouldPauseForAudioMode_pausesDuringCallAndResumesWhenNormal() {
        assertTrue(RecordingService.shouldPauseForAudioMode(AudioManager.MODE_RINGTONE))
        assertTrue(RecordingService.shouldPauseForAudioMode(AudioManager.MODE_IN_CALL))
        assertTrue(RecordingService.shouldPauseForAudioMode(AudioManager.MODE_IN_COMMUNICATION))
        assertFalse(RecordingService.shouldPauseForAudioMode(AudioManager.MODE_NORMAL))
    }
}
