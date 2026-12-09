package com.lab.ringcollect.feature.export

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.model.*
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.session.*
import com.lab.ringcollect.feature.export.crypto.ExportEncryptor
import java.nio.file.Files
import java.time.ZoneId
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real Room identity/dedup -> streaming RCE -> decrypt -> exact 1Hz row. Synthetic inputs only. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class HighRatePersistedExportTest {
    @Test fun persistedOneHzIdentitySurvivesDedupAndEncryptedExport() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, RingCollectDatabase::class.java).allowMainThreadQueries().build()
        val root = Files.createTempDirectory("synthetic-room-rate").toFile()
        try {
            val at = 1_794_441_600_000L
            val sample = SampleEntity(1, Metric.HR, at, 2, 73.0, null, null, 100, SampleSource.RING, null, null, 1)
            db.sampleDao().insertIgnore(sample)
            db.sampleDao().insertIgnore(sample) // duplicate history/realtime replay is one persisted identity
            db.sampleDao().insertIgnore(sample.copy(seq = 0, value = 57.0)) // ordinary HR same second stays distinct
            db.sampleDao().insertIgnore(sample.copy(enrollmentId = 2, value = 99.0)) // another enrollment must not export
            assertEquals(3, db.sampleDao().countAll())
            val owned = db.sampleDao().owned(1)
            assertEquals(2, owned.size)
            val session = CollectionSession(id = 1, sessionUuid = "synthetic-room", ringSessionId = 7,
                enrollmentId = 1, kind = SessionKind.SLEEP, startUtcMs = at, endUtcMs = at + 60_000,
                startTzOffsetMin = 0, status = SessionStatus.ENDED, maxDurationMin = 840,
                createdUtcMs = at, updatedUtcMs = at + 60_000)
            val input = ExportBuildInput(Participant("SYNTHETIC", 1, "https://example.invalid", 1), 1,
                ExportMode.FULL, at, at + 60_000,
                listOf(DeviceEntity(1, RingType.XALGO, "00:00:00:00:00:01", "SYNTHETIC", null, "1.16", null, null, 0, null)),
                owned, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap(), filesRoot = root,
                appMeta = ExportAppMeta("test", 1), phoneMeta = PhoneMeta("synthetic", 33), ouraCaptureMeta = OuraCaptureMeta(),
                zoneId = ZoneId.of("UTC"), enrollmentId = 1, sessionBundle = SessionExportBundle(sessions = listOf(session)))
            val rce = root.resolve("synthetic.rce")
            val key = ByteArray(32) { (it + 4).toByte() }
            ExportEncryptor().openEncryptingStream(rce.outputStream(), key).use { ExportZipBuilder(root).buildTo(input, it) }
            val decoded = root.resolve("decoded.zip")
            ExportEncryptor().decryptRceToZip(rce, decoded, key)
            ZipFile(decoded).use { zip ->
                val entry = zip.getEntry("sessions/20261112_SLEEP_001/own_ring/hr_1hz.csv")
                val rows = zip.getInputStream(entry).readBytes().decodeToString().removePrefix("\uFEFF").trim().lines()
                assertEquals(2, rows.size)
                assertTrue(rows[1].contains(",73.0,,100,true"))
                assertFalse(rows[1].contains("57.0")); assertFalse(rows[1].contains("99.0"))
            }
        } finally { db.close(); root.deleteRecursively() }
    }
}
