package com.autorecdav

import com.autorecdav.playback.RecordingSource
import com.autorecdav.playback.RemoteRecordingEntry
import com.autorecdav.playback.TimelinePlanner
import com.autorecdav.playback.TimelineSegment
import com.autorecdav.webdav.WebDavClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelinePlannerTest {

    @Test
    fun parseStartSecOfDay_parsesValidFileNames() {
        assertEquals(0.0, TimelinePlanner.parseStartSecOfDay("rec_20261225_000000.m4a")!!, 0.001)
        assertEquals(20 * 3600 + 42 * 60 + 2.0, TimelinePlanner.parseStartSecOfDay("rec_20261225_204202.m4a")!!, 0.001)
        assertEquals(23 * 3600 + 59 * 60 + 59.0, TimelinePlanner.parseStartSecOfDay("rec_20261225_235959.ogg")!!, 0.001)
    }

    @Test
    fun buildDaySegments_mergesRemoteAndLocalWithDeduplicationAndClamping() {
        val remote = listOf(
            RemoteRecordingEntry("rec_20261225_204202.m4a", 493_535L, "phone-rec/2026/12/25/rec_20261225_204202.m4a", "https://dav/1"),
            RemoteRecordingEntry("rec_20261225_204302.m4a", 493_531L, "phone-rec/2026/12/25/rec_20261225_204302.m4a", "https://dav/2"),
            // 其他日期应被过滤
            RemoteRecordingEntry("rec_20261224_235900.m4a", 490_000L, "phone-rec/2026/12/24/rec_20261224_235900.m4a", "https://dav/old")
        )
        val local = listOf(
            // 同名应被云端覆盖去重
            TimelineSegment("rec_20261225_204302.m4a", "file:///q/2", RecordingSource.LOCAL_QUEUE, 493_531L, 74582.0, 60.0),
            // 新切片尚未上传应保留
            TimelineSegment("rec_20261225_205000.m4a", "file:///q/3", RecordingSource.LOCAL_QUEUE, 490_000L, 75000.0, 60.0)
        )

        val segs = TimelinePlanner.buildDaySegments(remote, local, "2026/12/25", 64_000)
        assertEquals(3, segs.size)
        assertEquals(RecordingSource.REMOTE, segs[0].source)
        assertEquals(RecordingSource.REMOTE, segs[1].source)
        assertEquals(RecordingSource.LOCAL_QUEUE, segs[2].source)
        // 第一片 end 不能超过第二片 start（严丝合缝无重叠）
        assertTrue(segs[0].endSecOfDay <= segs[1].startSecOfDay + 0.001)
    }

    @Test
    fun resolveSeekTarget_hitsInsideSegmentAndSkipsGaps() {
        val segs = listOf(
            TimelineSegment("rec_20261225_100000.m4a", "u1", RecordingSource.REMOTE, 480_000L, 36000.0, 60.0),
            TimelineSegment("rec_20261225_101000.m4a", "u2", RecordingSource.REMOTE, 480_000L, 36600.0, 60.0)
        )

        // 命中第一片内部 10:00:25
        val hit = TimelinePlanner.resolveSeekTarget(segs, 36025.0)
        assertNotNull(hit)
        assertEquals(0, hit!!.segmentIndex)
        assertEquals(25_000L, hit.offsetMs)
        assertFalse(hit.jumpedGap)

        // 落在空档 10:05:00 -> 自动吸附到 10:10:00 第二片开头
        val gap = TimelinePlanner.resolveSeekTarget(segs, 36300.0)
        assertNotNull(gap)
        assertEquals(1, gap!!.segmentIndex)
        assertEquals(0L, gap.offsetMs)
        assertTrue(gap.jumpedGap)

        // 拖过最后一片 -> 停在末尾前 3 秒
        val tail = TimelinePlanner.resolveSeekTarget(segs, 80000.0)
        assertNotNull(tail)
        assertEquals(1, tail!!.segmentIndex)
        assertEquals(57_000L, tail.offsetMs)
        assertTrue(tail.jumpedGap)
    }

    @Test
    fun parsePropfindDirectoryList_parsesStandardDavXmlAndSkipsCollection() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<D:multistatus xmlns:D="DAV:">
  <D:response>
    <D:href>/webdav/phone-rec/2026/12/25/</D:href>
    <D:propstat><D:prop>
      <D:resourcetype><D:collection xmlns:D="DAV:"/></D:resourcetype>
      <D:displayname>25</D:displayname>
    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
  <D:response>
    <D:href>/webdav/phone-rec/2026/12/25/rec_20261225_204202.m4a</D:href>
    <D:propstat><D:prop>
      <D:resourcetype></D:resourcetype>
      <D:getcontentlength>493535</D:getcontentlength>
      <D:displayname>rec_20261225_204202.m4a</D:displayname>
    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
  <D:response>
    <D:href>/webdav/phone-rec/2026/12/25/rec_20261225_204302.m4a</D:href>
    <D:propstat><D:prop>
      <D:resourcetype></D:resourcetype>
      <D:getcontentlength>493531</D:getcontentlength>
      <D:displayname>rec_20261225_204302.m4a</D:displayname>
    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
  <D:response>
    <D:href>/webdav/phone-rec/2026/12/25/ignore_me.txt</D:href>
    <D:propstat><D:prop>
      <D:resourcetype></D:resourcetype>
      <D:getcontentlength>12</D:getcontentlength>
      <D:displayname>ignore_me.txt</D:displayname>
    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
  </D:response>
</D:multistatus>"""

        val files = WebDavClient.parsePropfindDirectoryList(xml)
        assertEquals(2, files.size)
        assertEquals("rec_20261225_204202.m4a", files[0].fileName)
        assertEquals(493535L, files[0].sizeBytes)
        assertEquals("rec_20261225_204302.m4a", files[1].fileName)
    }
}
