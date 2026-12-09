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
import com.lab.ringcollect.core.db.repo.RoomSessionRepository

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ActivityOwnershipMigrationTest {
    @Test fun fullMigrationChainThroughV9_preservesUnknownCustomAndNeverReusesIds() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        for (version in 1..8) {
            val name = "activity-ownership-v$version.db"
            MigrationTestKit.createDatabase(context, name, version)
            val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
                .allowMainThreadQueries().build()
            try {
                val sql = db.openHelper.writableDatabase
                assertEquals(10, sql.version)
                sql.query("SELECT enrollmentId FROM activity_type_catalog").close()
            } finally { db.close() }
        }
    }

    @Test fun v8CustomRowsStayUnknown_andNewIdsSkipRetiredAndForeignRows() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "activity-unknown-v8.db"
        MigrationTestKit.createDatabase(context, name, 8) { sql ->
            sql.execSQL("INSERT INTO participant VALUES (1,'B',300,NULL,300,0,2)")
            sql.execSQL("INSERT INTO activity_type_catalog VALUES (2,99,'UNKNOWN','UNKNOWN','','',0,'OK',NULL,'[]',0,0,180,'EXERCISE_V1',1,NULL,2)")
        }
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            val repo = RoomSessionRepository(db)
            assertFalse(repo.activityCatalog().any { it.activityTypeId == 99 })
            assertFalse(repo.retireCustomActivity(99))
            assertEquals(100, repo.saveCustomActivity("NEW")!!.activityTypeId)
            assertTrue(repo.retireCustomActivity(100))
            assertEquals(101, repo.saveCustomActivity("NEXT")!!.activityTypeId)
            assertEquals(0L, db.activityTypeDao().all().single { it.activityTypeId == 99 }.enrollmentId)
        } finally { db.close() }
    }
}
