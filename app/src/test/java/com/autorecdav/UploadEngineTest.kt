package com.autorecdav

import com.autorecdav.webdav.RemoteStorageClient
import com.autorecdav.webdav.UploadEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class UploadEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeWebDavClient : RemoteStorageClient {
        val createdDirs = mutableListOf<String>()
        val uploaded = mutableMapOf<String, Long>()
        var overrideRemoteSize: Long? = null
        var failUpload = false
        var returnNullSize = false

        override fun ensureDirectoryRecursive(relativeDir: String) {
            createdDirs.add(relativeDir)
        }

        override fun uploadFile(localFile: File, remoteRelativePath: String, contentType: String): Int {
            if (failUpload) throw IOException("simulated network timeout")
            uploaded[remoteRelativePath] = localFile.length()
            return 201
        }

        override fun getRemoteFileSize(remoteRelativePath: String): Long? {
            if (returnNullSize) return null
            return overrideRemoteSize ?: uploaded[remoteRelativePath]
        }

        override fun deleteRemoteFile(remoteRelativePath: String): Boolean {
            return uploaded.remove(remoteRelativePath) != null
        }
    }

    private fun createAudioFile(dir: File, name: String, sizeBytes: Int = 2048): File {
        val f = File(dir, name)
        f.writeBytes(ByteArray(sizeBytes) { 0x42 })
        return f
    }

    @Test
    fun syncQueue_uploadsVerifiesAndDeletesLocalWhenSizeMatches() {
        val queue = tempFolder.newFolder("queue")
        val f1 = createAudioFile(queue, "rec_20261225_080000.m4a", 4096)
        val fake = FakeWebDavClient()

        val engine = UploadEngine(
            client = fake,
            remoteBaseDir = "/phone-rec",
            autoDeleteAfterUpload = true,
            strictVerifySize = true
        )

        val result = engine.syncQueue(queue)
        assertEquals(1, result.succeeded)
        assertEquals(1, result.deleted)
        assertEquals(0, result.failed)
        assertEquals(4096L, result.uploadedBytes)
        assertFalse("本地文件应在校验通过后被自动删除", f1.exists())
        assertTrue(fake.uploaded.containsKey("phone-rec/2026/12/25/rec_20261225_080000.m4a"))
    }

    @Test
    fun syncQueue_keepsLocalFileWhenRemoteSizeMismatches() {
        val queue = tempFolder.newFolder("queue_mismatch")
        val f1 = createAudioFile(queue, "rec_20261225_090000.m4a", 4096)
        val fake = FakeWebDavClient().apply {
            overrideRemoteSize = 2048L // 模拟半截损坏
        }

        val engine = UploadEngine(
            client = fake,
            remoteBaseDir = "/phone-rec",
            autoDeleteAfterUpload = true,
            strictVerifySize = true
        )

        val result = engine.syncQueue(queue)
        assertEquals(0, result.succeeded)
        assertEquals(0, result.deleted)
        assertEquals(1, result.failed)
        assertTrue("字节校验不一致时严禁删除本地原件", f1.exists())
    }

    @Test
    fun syncQueue_keepsLocalFileWhenUploadFails() {
        val queue = tempFolder.newFolder("queue_fail")
        val f1 = createAudioFile(queue, "rec_20261225_100000.m4a", 3072)
        val fake = FakeWebDavClient().apply {
            failUpload = true
        }

        val engine = UploadEngine(
            client = fake,
            remoteBaseDir = "/phone-rec",
            autoDeleteAfterUpload = true,
            strictVerifySize = true
        )

        val result = engine.syncQueue(queue)
        assertEquals(0, result.succeeded)
        assertEquals(1, result.failed)
        assertTrue("上传失败时严禁删除本地原件", f1.exists())
    }

    @Test
    fun syncQueue_keepsLocalFileWhenAutoDeleteDisabled() {
        val queue = tempFolder.newFolder("queue_keep")
        val f1 = createAudioFile(queue, "rec_20261225_110000.m4a", 2048)
        val fake = FakeWebDavClient()

        val engine = UploadEngine(
            client = fake,
            remoteBaseDir = "/phone-rec",
            autoDeleteAfterUpload = false,
            strictVerifySize = true
        )

        val result = engine.syncQueue(queue)
        assertEquals(1, result.succeeded)
        assertEquals(0, result.deleted)
        assertTrue("关闭自动删除时必须保留本地副本", f1.exists())
    }

    @Test
    fun syncQueue_skipsTempFiles() {
        val queue = tempFolder.newFolder("queue_tmp")
        val tmp = createAudioFile(queue, "rec_20261225_120000.m4a.tmp", 2048)
        val fake = FakeWebDavClient()

        val engine = UploadEngine(
            client = fake,
            remoteBaseDir = "/phone-rec",
            autoDeleteAfterUpload = true,
            strictVerifySize = true
        )

        val result = engine.syncQueue(queue)
        assertEquals(0, result.succeeded)
        assertEquals(0, result.failed)
        assertTrue(tmp.exists())
    }

    @Test
    fun syncQueue_invokesVerifiedLocalHookBeforeDeleteAndSurvivesHookError() {
        val queue = tempFolder.newFolder("queue_hook")
        val f1 = createAudioFile(queue, "rec_20261228_100000.m4a", 3072)
        val fake = FakeWebDavClient()
        var hookSawExistingFile = false
        var hookCapturedSize = -1L

        val engine = UploadEngine(
            client = fake,
            remoteBaseDir = "/phone-rec",
            autoDeleteAfterUpload = true,
            strictVerifySize = true,
            onVerifiedLocalFile = { file ->
                hookSawExistingFile = file.exists()
                hookCapturedSize = file.length()
                throw IOException("simulated cache write failure")
            }
        )

        val result = engine.syncQueue(queue)
        assertTrue("hook must run before local deletion", hookSawExistingFile)
        assertEquals(3072L, hookCapturedSize)
        assertEquals(1, result.succeeded)
        assertEquals(1, result.deleted)
        assertFalse("hook failure must not block verified deletion", f1.exists())
    }
}
