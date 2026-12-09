package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 5 → 6：`participant` / `participant_history` / `export_record` 增加 `enrollmentId`（D10 #2）。
 * 已结束的入组按历史行 id 编号 1..n，当前入组 = n+1；导出记录按创建时间归到当时有效的入组。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class Migration5to6Test {

    @Test
    fun migration56Defined() {
        assertEquals(5, MIGRATION_5_6.startVersion)
        assertEquals(6, MIGRATION_5_6.endVersion)
    }

    private fun export(id: Int, created: Long) =
        "INSERT INTO export_record (id, createdUtcMs, rangeStartUtcMs, rangeEndUtcMs, fileName, bytes, sha256, savedPath, uploadId, uploadedUtcMs, uploadStatus) " +
            "VALUES ($id, $created, 0, $created, 'f$id.rce', 1, 'ab', NULL, NULL, NULL, 'NONE')"

    @Test
    fun migratesV5ToV6_numbersEnrollments_andAttributesExports() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "mig-5-6.db"
        MigrationTestKit.createDatabase(context, name, 5) { raw ->
            raw.execSQL("INSERT INTO participant (id, code, consentAtUtcMs, serverUrl, enrolledAtUtcMs, showCyclePrediction) VALUES (1, 'P3', 2000, 'https://x', 2000, 0)")
            raw.execSQL("INSERT INTO participant_history (id, code, consentAtUtcMs, serverUrl, enrolledAtUtcMs, showCyclePrediction, endedAtUtcMs, endReason) VALUES (1, 'P1', 100, NULL, 100, 0, 1000, 'NO_UNEXPORTED_DATA')")
            raw.execSQL("INSERT INTO participant_history (id, code, consentAtUtcMs, serverUrl, enrolledAtUtcMs, showCyclePrediction, endedAtUtcMs, endReason) VALUES (2, 'P2', 1100, NULL, 1100, 1, 1900, 'SKIPPED_BY_RESEARCHER')")
            raw.execSQL(export(1, 500))
            raw.execSQL(export(2, 1500))
            raw.execSQL(export(3, 3000))
        }
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(3L, db.participantDao().get()!!.enrollmentId)
            assertEquals(listOf(1L, 2L), db.participantHistoryDao().all().map { it.enrollmentId })
            // v8 does not trust v6's fallback owner for ranges starting before an enrollment.
            assertEquals(0L, db.exportRecordDao().getById(1)!!.enrollmentId)
            assertEquals(0L, db.exportRecordDao().getById(2)!!.enrollmentId)
            assertEquals(0L, db.exportRecordDao().getById(3)!!.enrollmentId)
            assertEquals(null, db.exportRecordDao().lastRangeEndUtcMs(3))
            assertEquals(null, db.exportRecordDao().lastRangeEndUtcMs(1))
            assertEquals(3L, (db.participantHistoryDao().maxEnrollmentId() ?: 0) + 1)
        } finally {
            db.close()
        }
    }

    @Test
    fun migratesV5ToV6_emptyDatabaseStillValid() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "mig-5-6-empty.db"
        MigrationTestKit.createDatabase(context, name, 5)
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(null, db.participantDao().get())
            assertEquals(0, db.participantHistoryDao().count())
        } finally {
            db.close()
        }
    }
}
