package com.autorecdav

import com.autorecdav.util.FormatUtils
import com.autorecdav.webdav.WebDavClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDavLogicTest {

    @Test
    fun normalizeBaseUrl_stripsTrailingSlashAndValidatesScheme() {
        assertEquals("https://dav.example.com/dav", WebDavClient.normalizeBaseUrl("  https://dav.example.com/dav///  "))
        assertEquals("http://192.168.1.10:8080", WebDavClient.normalizeBaseUrl("http://192.168.1.10:8080/"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun normalizeBaseUrl_rejectsInvalidScheme() {
        WebDavClient.normalizeBaseUrl("ftp://example.com/dav")
    }

    @Test(expected = IllegalArgumentException::class)
    fun splitCleanSegments_blocksPathTraversal() {
        WebDavClient.splitCleanSegments("/phone-rec/../../etc")
    }

    @Test
    fun joinPaths_normalizesSlashes() {
        assertEquals("phone-rec/2026/12/25/rec_1.m4a", WebDavClient.joinPaths("/phone-rec/", "2026/12/25/rec_1.m4a"))
        assertEquals("2026/12/25", WebDavClient.joinPaths("", "/2026/12/25/"))
    }

    @Test
    fun parseContentLengthFromPropfind_parsesVariousNamespaces() {
        val xml1 = """<?xml version="1.0"?><D:multistatus xmlns:D="DAV:"><D:response><D:propstat><D:prop><D:getcontentlength>1440288</D:getcontentlength></D:prop></D:propstat></D:response></D:multistatus>"""
        val xml2 = """<multistatus><response><prop><getcontentlength>512</getcontentlength></prop></response></multistatus>"""
        val xml3 = """<d:multistatus><d:response><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:response></d:multistatus>"""

        assertEquals(1440288L, WebDavClient.parseContentLengthFromPropfind(xml1))
        assertEquals(512L, WebDavClient.parseContentLengthFromPropfind(xml2))
        assertNull(WebDavClient.parseContentLengthFromPropfind(xml3))
    }

    @Test
    fun basicAuthHeader_encodesUtf8Credentials() {
        val header = WebDavClient.buildBasicAuthHeader("admin", "p@ss:123")
        assertTrue(header.startsWith("Basic "))
        assertEquals("Basic YWRtaW46cEBzczoxMjM=", header)
    }

    @Test
    fun extractArchiveDatePath_extractsDateFromFileName() {
        assertEquals("2026/12/25", FormatUtils.extractArchiveDatePath("rec_20261225_201500.m4a", 0L))
        assertEquals("2026/01/03", FormatUtils.extractArchiveDatePath("rec_20260103_000001.ogg", 0L))
    }

    @Test
    fun encodePathSegment_encodesChineseAndSpaces() {
        assertEquals("%E5%BD%95%E9%9F%B3", WebDavClient.encodePathSegment("录音"))
        assertEquals("my%20rec", WebDavClient.encodePathSegment("my rec"))
    }

    @Test
    fun formatUtils_formatsBytesAndDuration() {
        assertEquals("0 B", FormatUtils.formatBytes(0L))
        assertEquals("14.40 MB", FormatUtils.formatBytes(14_400_000L))
        assertEquals("05:09", FormatUtils.formatDuration(309L))
        assertEquals("01:02:03", FormatUtils.formatDuration(3723L))
    }
}
