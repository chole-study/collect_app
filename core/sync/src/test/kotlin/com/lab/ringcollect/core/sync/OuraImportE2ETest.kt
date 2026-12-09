package com.lab.ringcollect.core.sync

import android.net.Uri
import com.lab.ringcollect.core.model.BatchToken
import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.ParsedCapture
import com.lab.ringcollect.core.model.RawPacket
import com.lab.ringcollect.core.model.Sample
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.repo.OuraZipImportProgress
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.source.ouracapture.config.OuraImportPreferences
import com.lab.ringcollect.source.ouracapture.saf.DocumentTreeZipScanner
import com.lab.ringcollect.source.ouracapture.saf.NoOpSafImportLauncher
import com.lab.ringcollect.source.ouracapture.saf.SafZipCaptureSource
import com.lab.ringcollect.source.ouracapture.store.FileCaptureStore
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import com.lab.ringcollect.source.ouracapture.zipimport.CaptureZipImporter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 提交（`commit`）发生的瞬间，记下数据库里 `capture_file.parsed` 的状态：采集文件必须先入库、再放行 WP1。 */
private class CommitSpy(private val delegate: CaptureSource, private val env: () -> SyncTestEnv) : CaptureSource by delegate {
    val parsedAtCommit = ArrayList<List<Boolean>>()
    override suspend fun commit(token: BatchToken) {
        parsedAtCommit += env().db.captureFileDao().all().map { it.parsed }
        delegate.commit(token)
    }
}

/**
 * Oura ZIP 导入整条链：真实的 `SafZipCaptureSource` → `CaptureZipImporter` → `FileCaptureStore` → `RoomCaptureFileIndex`
 * → 编排层（解析、落库、commit）→ Room。ZIP 现场合成，不碰真机。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OuraImportE2ETest {

    private lateinit var env: SyncTestEnv
    private lateinit var spy: CommitSpy
    private var parserFails = false
    private lateinit var importerRef: CaptureZipImporter
    private val parser = StubParser { file ->
        if (parserFails) throw IllegalStateException("parser broken")
        val now = System.currentTimeMillis()
        ParsedCapture(
            rawPackets = listOf(RawPacket(deviceId = file.deviceId, hostUtcMs = now, kind = "oura_event", deviceTs = "1", payload = byteArrayOf(1, 2), decoderVersion = "stub")),
            samples = listOf(Sample(deviceId = file.deviceId, metric = Metric.HR, tsUtcMs = now - 1_000, value = 61.0, rawIndex = 0)),
        )
    }

    @Before
    fun setUp() {
        env = SyncTestEnv(
            parsers = setOf(parser),
            captureFactory = { e ->
                val index = RoomCaptureFileIndex(e.db, e.ouraResolver)
                val store = FileCaptureStore(e.context, index)
                val verifier = CaptureArchiveVerifier()
                val importer = CaptureZipImporter(e.context, verifier, store).also { importerRef = it }
                val real = SafZipCaptureSource(
                    e.context, OuraImportPreferences(e.context), importer, NoOpSafImportLauncher(),
                    DocumentTreeZipScanner(e.context), store, verifier, e.ouraResolver,
                )
                CommitSpy(real) { env }.also { spy = it }
            },
        )
    }

    @After
    fun tearDown() = env.close()

    @Test fun pendingOwnedByAIsNotParsedOrDerivedByBImport() = runBlocking {
        env.ouraResolver.resolve(1)
        val oldPath="oura_capture/1/old-pending"
        File(env.context.filesDir,oldPath).apply { parentFile!!.mkdirs();writeText("A-private") }
        env.db.captureFileDao().insert(com.lab.ringcollect.core.db.entity.CaptureFileEntity(
            "device/codex_ble/events.tsv",1,9,"old-A",oldPath,100,null,false,null,1,true,
        ))
        env.db.participantHistoryDao().insert(com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity(
            code="A",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,showCyclePrediction=false,endedAtUtcMs=200,endReason="END",enrollmentId=1,
        ))
        env.db.participantDao().deleteAll()
        env.db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="B",consentAtUtcMs=300,serverUrl=null,enrolledAtUtcMs=300,enrollmentId=2))
        val result=env.orchestrator.importOura(SyncTrigger.MANUAL,uriOf("B.zip",zip()))
        assertFalse(result.complete)
        assertEquals(SyncError.OWNER_BOUNDARY_REQUIRED,result.error)
        assertEquals(0,parser.calls)
        assertEquals(0,env.db.sampleDao().countAll())
        assertEquals(1L,env.db.captureFileDao().get("device/codex_ble/events.tsv",1)!!.enrollmentId)
        assertFalse(env.db.captureFileDao().get("device/codex_ble/events.tsv",1)!!.parsed)
    }

    // ---------------------------------------------------------------- 合成 ZIP

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun zip(
        data: Map<String, ByteArray> = mapOf("device/codex_ble/events.tsv" to "direction\tlen\nrx\t4\n".toByteArray()),
        complete: Boolean = true,
    ): ByteArray {
        val manifest = buildString {
            append("path\tbytes\tsha256\n")
            for ((p, b) in data.entries.sortedBy { it.key }) append(p).append('\t').append(b.size).append('\t').append(sha(b)).append('\n')
        }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            fun put(path: String, bytes: ByteArray) {
                z.putNextEntry(ZipEntry(path)); z.write(bytes); z.closeEntry()
            }
            put("README.txt", "test".toByteArray())
            put("export_info.json", "{}".toByteArray())
            put("manifest.tsv", manifest.toByteArray())
            for ((p, b) in data.entries.sortedBy { it.key }) put(p, b)
            put("export_completed.json", """{"complete":$complete,"files":${data.size}}""".toByteArray())
        }
        return out.toByteArray()
    }

    private fun uriOf(name: String, bytes: ByteArray): String {
        // Robolectric 的 ContentResolver 不会读 file:// 或真实 SAF；登记一个一次性的输入流，等价于用户选好的文件\r
        val uri = Uri.parse("content://oura.test/$name")
        shadowOf(env.context.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))
        return uri.toString()
    }

    private fun hr() = runBlocking { env.db.sampleDao().listInRange(0, Long.MAX_VALUE).filter { it.metric == Metric.HR && it.source == com.lab.ringcollect.core.model.SampleSource.RING } }

    // ---------------------------------------------------------------- 测试

    @Test
    fun fixtureZipPassesTheVerifierAndIsReadableThroughTheContentResolver() {
        val bytes = zip()
        assertTrue(CaptureArchiveVerifier().verify(bytes.inputStream()).toString(), CaptureArchiveVerifier().verify(bytes.inputStream()) is CaptureArchiveVerifier.Result.Success)
        val uri = uriOf("fixture.zip", bytes)
        val read = env.context.contentResolver.openInputStream(Uri.parse(uri))!!.use { it.readBytes() }
        assertEquals(bytes.size, read.size)
        val id = runBlocking { env.ouraResolver.resolve() }
        val events = runBlocking { runCatching { importerRef.importFromUri(id, Uri.parse(uriOf("fixture2.zip", bytes)), 1).toList() } }
        assertTrue(events.exceptionOrNull()?.stackTraceToString() ?: events.toString(), events.isSuccess)
    }

    @Test
    fun goodZip_savesFiles_parses_persists_thenCommits() = runBlocking {
        val outcome = env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("good.zip", zip()))

        assertTrue("error=${outcome.error}", outcome.complete)
        assertNull(outcome.error)
        val files = env.db.captureFileDao().all()
        assertEquals(1, files.size)
        val f = files.single()
        assertTrue("localPath keeps the export-compatible prefix: ${f.localPath}", f.localPath.startsWith("oura_capture/"))
        assertTrue("file on disk", File(env.context.filesDir, f.localPath).exists())
        assertTrue("parsed flag", f.parsed)
        assertEquals(1, hr().size)
        assertEquals(1, env.db.rawPacketDao().countAll())
        assertNotNull("latest-data time recorded", env.prefs.latestDataUtcMs(outcome.deviceId))
        val session = env.db.syncSessionDao().get(outcome.sessionId)!!
        assertTrue(session.complete)

        // 提交（放行 WP1）发生时，文件已入库且已解析
        assertEquals(listOf(listOf(true)), spy.parsedAtCommit)
        // 设备行是 Oura，且不是写死的 1
        assertEquals(com.lab.ringcollect.core.model.RingType.OURA, env.db.deviceDao().getById(outcome.deviceId)!!.ringType)
    }

    @Test
    fun importingTheSameZipTwiceIsIdempotent() = runBlocking {
        val bytes = zip()
        env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("a.zip", bytes))
        val before = env.db.captureFileDao().all()
        val second = env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("b.zip", bytes))

        assertTrue(second.complete)
        assertEquals(before, env.db.captureFileDao().all())
        assertEquals(1, hr().size)
        assertEquals(1, parser.calls)
    }

    @Test
    fun badZip_writesWarningToSession_andKeepsEarlierData() = runBlocking {
        env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("good.zip", zip()))
        val filesBefore = env.db.captureFileDao().all()
        val samplesBefore = env.db.sampleDao().countAll()

        val bad = env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("bad.zip", ByteArray(64) { it.toByte() }))

        assertFalse(bad.complete)
        assertNotNull(bad.error)
        val row = env.db.syncSessionDao().get(bad.sessionId)!!
        assertFalse(row.complete)
        assertEquals(bad.error, row.error)
        // D10 #4：结构化原因 + 文件名同时进 sync_session 与研究员日志
        assertNotNull(row.reasonCode)
        assertEquals("bad.zip", row.reasonFile)
        assertTrue(
            env.log.entries.any { it.message.contains("rejected") && it.fields["reason_code"] == row.reasonCode && it.fields["file"] == "bad.zip" },
        )
        // 既有数据一个都没少
        assertEquals(filesBefore, env.db.captureFileDao().all())
        assertEquals(samplesBefore, env.db.sampleDao().countAll())
        assertTrue(env.log.entries.any { it.level == "WARN" && it.message.contains("rejected") })
    }

    @Test
    fun incompleteExport_isRejectedWithoutSavingAnything() = runBlocking {
        val outcome = env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("half.zip", zip(complete = false)))

        assertFalse(outcome.complete)
        assertNotNull(outcome.error)
        assertTrue(env.db.captureFileDao().all().isEmpty())
        assertEquals(0, hr().size)
    }

    @Test
    fun parserFailure_keepsFileUnparsed_andNextImportRetries() = runBlocking {
        parserFails = true
        val first = env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("good.zip", zip()))

        // 文件已保存，只是没解析成功：不丢数据，也不把整次导入标成失败
        assertTrue(first.complete)
        assertEquals(1, env.db.captureFileDao().all().size)
        assertFalse(env.db.captureFileDao().all().single().parsed)
        assertEquals(0, hr().size)
        assertTrue(env.log.entries.any { it.tag == "oura_import" && it.message.contains("failed to parse") })

        // 解析器修好之后，下一次导入（哪怕是个坏包）先把没解析的文件补解析
        parserFails = false
        env.orchestrator.importOura(SyncTrigger.MANUAL, uriOf("bad.zip", ByteArray(8)))
        assertTrue(env.db.captureFileDao().all().single().parsed)
        assertEquals(1, hr().size)
    }

    @Test
    fun uiFlow_reportsSuccessAndFailure() = runBlocking {
        val ok = env.orchestrator.importOuraZip(uriOf("good.zip", zip())).toList()
        assertTrue(ok.last() is OuraZipImportProgress.Succeeded)

        val bad = env.orchestrator.importOuraZip(uriOf("bad.zip", ByteArray(8))).toList()
        val last = bad.last()
        assertTrue("last=$last", last is OuraZipImportProgress.Failed)
        assertFalse((last as OuraZipImportProgress.Failed).message.isBlank())
    }

    @Test
    fun scheduledAutoImportWithoutAuthorizedFolder_isSkippedQuietly() = runBlocking {
        val outcome = env.orchestrator.importOura(SyncTrigger.SCHEDULED, null)

        assertNotNull(outcome.skippedReason)
        assertEquals(0, env.db.syncSessionDao().count())
        assertTrue(spy.parsedAtCommit.isEmpty())
    }
}
