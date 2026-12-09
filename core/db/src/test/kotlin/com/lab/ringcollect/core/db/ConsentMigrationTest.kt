package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ConsentMigrationTest {
    @Test fun migrationDoesNotInventConsentForCurrentOrHistoricalZeroRows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "consent-migration-synthetic.db"
        MigrationTestKit.createDatabase(context, name, 9) { sql ->
            sql.execSQL("INSERT INTO participant (id,code,consentAtUtcMs,serverUrl,enrolledAtUtcMs,showCyclePrediction,enrollmentId) VALUES (1,'CURRENT',0,NULL,200,0,2)")
            sql.execSQL("INSERT INTO participant_history (code,consentAtUtcMs,serverUrl,enrolledAtUtcMs,showCyclePrediction,endedAtUtcMs,endReason,enrollmentId) VALUES ('OLD',0,NULL,100,0,150,'SYNTHETIC',1)")
        }
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            assertEquals(10, db.openHelper.readableDatabase.version)
            assertEquals(0L, db.participantDao().get()!!.consentAtUtcMs)
            assertEquals("", db.participantDao().get()!!.consentVersion)
            assertEquals(0L, db.participantHistoryDao().byEnrollment(1)!!.consentAtUtcMs)
            assertEquals("", db.participantHistoryDao().byEnrollment(1)!!.consentVersion)
            assertTrue(runCatching { db.requireCurrentEnrollment(2) }.isFailure)
        } finally { db.close() }
    }
}
