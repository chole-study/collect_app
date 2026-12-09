package com.lab.ringcollect.feature.export.upload

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.UploadStatus
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * WP4：上传 Worker 整条链（真实的 `ExportUploadWorker` + `UploadApiClient` + Room + MockWebServer）：
 * 建立上传 → 查进度 → 传分块 → 完成校验；失败可重试且断点续传；令牌失效不重试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ExportUploadWorkerE2ETest {

    private class MemTokenStore(var token: String? = "secret-token") : UploadTokenStore {
        override suspend fun saveToken(enrollmentId: Long, token: String) { this.token = token }
        override suspend fun getToken(enrollmentId: Long): String? = token
        override suspend fun clear(enrollmentId: Long) { token = null }
    }

    private class MemResearchKeyStore : ResearchKeyStore {
        var keyB64: String? = null
        override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) { keyB64 = encoded }
        override suspend fun getKeyBytes(enrollmentId: Long): ByteArray? = keyB64?.let { Base64.getUrlDecoder().decode(it) }
        override suspend fun clear(enrollmentId: Long) { keyB64 = null }
    }

    private lateinit var context: Context
    private lateinit var db: RingCollectDatabase
    private lateinit var server: MockWebServer
    private val tokens = MemTokenStore()
    private lateinit var zip: File
    private var exportId = 0L
    private lateinit var zipBytes: ByteArray

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer().also { it.start() }
        val base = server.url("/").toString().removeSuffix("/")
        runBlocking {
            val json = """{"v":2,"participant":"P023","server":"$base","upload_token":"secret-token","research_key":"${Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(ResearchKeyStore.AES_KEY_BYTES) { 2 })}"}"""
            val qr = "RINGCOLLECT2:" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
            assertTrue(RoomParticipantRepository(db, tokens, MemResearchKeyStore()).enroll(qr) is EnrollResult.Success)
            zip = File(context.filesDir, "exports/1.rce").apply { parentFile?.mkdirs() }
            ExportEncryptor().openEncryptingStream(zip.outputStream(), ByteArray(32) { 2 }).use {
                it.write(ByteArray(1024) { n -> (n % 251).toByte() })
            }
            zipBytes = zip.readBytes()
            exportId = db.exportRecordDao().insert(
                ExportRecordEntity(
                    createdUtcMs = 1, rangeStartUtcMs = 0, rangeEndUtcMs = 1, fileName = "1.rce",
                    bytes = zipBytes.size.toLong(), sha256 = sha(zipBytes), savedPath = zip.absolutePath,
                    uploadId = null, uploadedUtcMs = null, uploadStatus = UploadStatus.PENDING,
                    enrollmentId = 1,
                ),
            )
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun worker(): ExportUploadWorker =
        TestListenableWorkerBuilder<ExportUploadWorker>(context)
            .setInputData(Data.Builder().putLong(ExportUploadWorker.KEY_EXPORT_ID, exportId).putString(ExportUploadWorker.KEY_ZIP_PATH, zip.absolutePath).putString(ExportUploadWorker.KEY_MANIFEST_JSON, """{"schema_version":1}""").build())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    ExportUploadWorker(appContext, workerParameters, db, tokens, UploadApiClient())
            })
            .build()

    private fun record() = runBlocking { db.exportRecordDao().getById(exportId)!! }

    @Test
    fun happyPath_uploadsChunkAndMarksVerified() {
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"upload_id":"u1","received_chunks":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"received_chunks":[],"status":"UPLOADING"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"VERIFIED"}"""))

        val result = runBlocking { worker().doWork() }

        assertEquals(ListenableWorker.Result.success(), result)
        val r = record()
        assertEquals(UploadStatus.VERIFIED, r.uploadStatus)
        assertTrue(r.uploadedUtcMs != null)

        val create = server.takeRequest()
        assertEquals("POST", create.method)
        assertEquals("/api/v1/uploads", create.path)
        assertEquals("Bearer secret-token", create.getHeader("Authorization"))
        val body = create.body.readUtf8()
        assertTrue(body.contains("\"participant\":\"P023\""))
        assertTrue(body.contains(sha(zipBytes)))
        assertEquals("/api/v1/uploads/u1", server.takeRequest().path)
        val chunk = server.takeRequest()
        assertEquals("PUT", chunk.method)
        assertEquals("/api/v1/uploads/u1/chunks/0", chunk.path)
        assertEquals(sha(zipBytes), chunk.getHeader("X-Chunk-SHA256"))
        assertTrue(chunk.body.readByteArray().contentEquals(zipBytes))
        assertEquals("/api/v1/uploads/u1/complete", server.takeRequest().path)
    }

    @Test
    fun serverErrorRetries_andNextAttemptSkipsChunksTheServerAlreadyHas() {
        // 第一次：分块传完，但"完成"时服务器返回 500
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"upload_id":"u1","received_chunks":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"received_chunks":[],"status":"UPLOADING"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(500).setBody("oops"))
        assertEquals(ListenableWorker.Result.retry(), runBlocking { worker().doWork() })
        assertTrue("not verified yet", record().uploadStatus != UploadStatus.VERIFIED)
        repeat(4) { server.takeRequest() }

        // 第二次：服务器已有分块 0 → 不再上传，直接完成
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"upload_id":"u1","received_chunks":[0]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"received_chunks":[0],"status":"UPLOADING"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"VERIFIED"}"""))
        assertEquals(ListenableWorker.Result.success(), runBlocking { worker().doWork() })
        assertEquals(UploadStatus.VERIFIED, record().uploadStatus)
        val paths = (1..3).map { server.takeRequest().path }
        assertEquals(listOf("/api/v1/uploads", "/api/v1/uploads/u1", "/api/v1/uploads/u1/complete"), paths)
    }

    @Test
    fun invalidTokenIsNotRetried_andMarksFailed() {
        server.enqueue(MockResponse().setResponseCode(401))
        val result = runBlocking { worker().doWork() }
        assertEquals(ListenableWorker.Result.failure(), result)
        assertEquals(UploadStatus.FAILED, record().uploadStatus)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun alreadyVerifiedOnServerCompletesWithoutUploadingAgain() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"upload_id":"u1","received_chunks":[0],"status":"VERIFIED"}"""))
        assertEquals(ListenableWorker.Result.success(), runBlocking { worker().doWork() })
        assertEquals(UploadStatus.VERIFIED, record().uploadStatus)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun missingTokenOrZipFailsWithoutAnyNetworkCall() {
        tokens.token = null
        assertEquals(ListenableWorker.Result.failure(), runBlocking { worker().doWork() })
        assertEquals(0, server.requestCount)
        tokens.token = "secret-token"
        zip.delete()
        assertEquals(ListenableWorker.Result.failure(), runBlocking { worker().doWork() })
        assertEquals(0, server.requestCount)
    }

    @Test fun legacyZipIsRejectedWithoutNetwork() = runBlocking {
        zip = File(context.filesDir, "exports/legacy.zip").apply { writeBytes(byteArrayOf(0x50, 0x4b, 3, 4)) }
        db.exportRecordDao().update(record().copy(fileName = "legacy.zip", bytes = zip.length(), sha256 = sha(zip.readBytes())))
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(0, server.requestCount)
    }

    @Test fun renamedPlaintextAndCorruptHeaderAreRejectedWithoutNetwork() = runBlocking {
        zip.writeBytes(byteArrayOf(0x50, 0x4b, 3, 4) + ByteArray(64))
        db.exportRecordDao().update(record().copy(bytes = zip.length(), sha256 = sha(zip.readBytes())))
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(0, server.requestCount)
    }

    @Test fun changedEncryptedFileHashIsRejectedWithoutNetwork() = runBlocking {
        val altered = zip.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        zip.writeBytes(altered)
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(0, server.requestCount)
    }

    @Test fun invalidatedEncryptedRecordIsRejectedAndStaysInvalidated() = runBlocking {
        db.exportRecordDao().update(record().copy(uploadStatus = UploadStatus.NEEDS_REEXPORT))
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(0, server.requestCount)
        assertEquals(UploadStatus.NEEDS_REEXPORT, record().uploadStatus)
    }

    @Test fun unknownEnrollmentCannotBorrowCurrentCredentials() = runBlocking {
        db.exportRecordDao().update(record().copy(enrollmentId = 0))
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(0, server.requestCount)
    }

    @Test fun invalidationDuringUploadCannotBeOverwrittenByVerified() = runBlocking {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                runBlocking {
                    db.exportRecordDao().update(record().copy(uploadStatus = UploadStatus.NEEDS_REEXPORT))
                }
                return MockResponse().setResponseCode(200)
                    .setBody("""{"upload_id":"u1","received_chunks":[0],"status":"VERIFIED"}""")
            }
        }
        assertEquals(ListenableWorker.Result.failure(), worker().doWork())
        assertEquals(UploadStatus.NEEDS_REEXPORT, record().uploadStatus)
    }
}
