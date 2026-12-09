package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OwnershipMigrationTest {
    @Test fun soleTrustedDirectSourceRecoversLinkedRowsButKeepsOrphansAndDerivedUnknown() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name="ownership-direct-v7.db"
        MigrationTestKit.createDatabase(context,name,7) { raw ->
            raw.execSQL("INSERT INTO participant VALUES (1,'A',100,NULL,100,0,1)")
            raw.execSQL("INSERT INTO device VALUES (1,'XALGO','synthetic','old-serial',NULL,NULL,NULL,'old-code',100,NULL)")
            raw.execSQL("INSERT INTO sync_session VALUES (1,1,'MANUAL',350,360,NULL,NULL,1,1,1,NULL,NULL,NULL,NULL)")
            raw.execSQL("INSERT INTO raw_packet VALUES (1,1,1,350,'trusted','1',150,X'41',NULL,'test')")
            raw.execSQL("INSERT INTO raw_packet VALUES (2,1,999,350,'orphan','2',151,X'42',NULL,'test')")
            raw.execSQL("INSERT INTO sample VALUES (1,'HR',150,0,71,NULL,NULL,NULL,'RING',1,NULL)")
            raw.execSQL("INSERT INTO sample VALUES (1,'HR',150,1,72,NULL,NULL,NULL,'DERIVED',NULL,NULL)")
            raw.execSQL("INSERT INTO sample VALUES (1,'HR',151,0,73,NULL,NULL,NULL,'RING',2,NULL)")
        }
        val db=Room.databaseBuilder(context,RingCollectDatabase::class.java,name).addMigrations(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            db.openHelper.writableDatabase.query("SELECT enrollmentId FROM raw_packet ORDER BY id").use { c ->
                assertTrue(c.moveToNext());assertEquals(1L,c.getLong(0));assertTrue(c.moveToNext());assertEquals(0L,c.getLong(0))
            }
            db.openHelper.writableDatabase.query("SELECT COUNT(*),SUM(enrollmentId) FROM sample").use { c ->
                assertTrue(c.moveToNext());assertEquals(3,c.getInt(0));assertEquals(1,c.getInt(1))
            }
            db.openHelper.writableDatabase.query("SELECT serial,deviceCode,mac FROM enrollment_device").use { c ->
                assertTrue(c.moveToNext());assertTrue(c.isNull(0));assertTrue(c.isNull(1));assertEquals("",c.getString(2))
            }
        } finally { db.close() }
    }

    @Test fun previouslyParsedForeignCaptureCannotAcquireOwnerThroughRetrySyncTime() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name="ownership-parsed-capture-v7.db"
        MigrationTestKit.createDatabase(context,name,7) { raw ->
            raw.execSQL("INSERT INTO participant VALUES (1,'B',300,NULL,300,0,2)")
            raw.execSQL("INSERT INTO participant_history VALUES (1,'A',100,NULL,100,0,200,'END',1)")
            raw.execSQL("INSERT INTO device VALUES (1,'OURA','00:00:00:00:00:00','B-serial',NULL,NULL,NULL,'B-code',300,NULL)")
            raw.execSQL("INSERT INTO sync_session VALUES (1,1,'MANUAL',350,360,NULL,NULL,1,1,1,NULL,NULL,NULL,NULL)")
            raw.execSQL("INSERT INTO raw_packet VALUES (1,1,1,150,'A-old-event','1',150,X'41',NULL,'test')")
            raw.execSQL("INSERT INTO sample VALUES (1,'HR',150,0,71,NULL,NULL,NULL,'RING',1,NULL)")
            raw.execSQL("INSERT INTO device VALUES (2,'XALGO','old-shared-ring',NULL,NULL,NULL,NULL,NULL,100,NULL)")
            raw.execSQL("INSERT INTO sync_session VALUES (2,2,'MANUAL',350,360,NULL,NULL,1,1,1,NULL,NULL,NULL,NULL)")
            raw.execSQL("INSERT INTO raw_packet VALUES (2,2,2,350,'A-backlog','1',150,X'42',NULL,'test')")
            raw.execSQL("INSERT INTO sample VALUES (2,'HR',150,0,72,NULL,NULL,NULL,'RING',2,NULL)")
        }
        val db=Room.databaseBuilder(context,RingCollectDatabase::class.java,name).addMigrations(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            for (table in listOf("raw_packet","sample")) db.openHelper.writableDatabase.query("SELECT COUNT(*),SUM(enrollmentId) FROM $table").use { c ->
                assertTrue(c.moveToNext()); assertEquals(2,c.getInt(0)); assertEquals("$table must remain unknown without source provenance",0,c.getInt(1))
            }
        } finally { db.close() }
    }

    @Test fun overlappingAndDuplicateLifecyclesDoNotAssignAnyLocalRoots() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name="ownership-overlap-v7.db"
        MigrationTestKit.createDatabase(context,name,7) { raw ->
            raw.execSQL("INSERT INTO participant VALUES (1,'B',150,NULL,150,0,2)")
            raw.execSQL("INSERT INTO participant_history VALUES (1,'A',100,NULL,100,0,200,'END',1)")
            raw.execSQL("INSERT INTO participant_history VALUES (2,'DUP',300,NULL,300,0,400,'END',1)")
            for ((id,time) in listOf(1 to 125,2 to 175,3 to 350)) raw.execSQL("INSERT INTO user_label (id,type,startUtcMs,valueJson,createdUtcMs,updatedUtcMs,deleted,source) VALUES ($id,'LH_TEST',1,'{}',$time,$time,0,'USER')")
        }
        val db=Room.databaseBuilder(context,RingCollectDatabase::class.java,name).addMigrations(MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10).allowMainThreadQueries().build()
        try {
            db.openHelper.writableDatabase.query("SELECT COUNT(*),SUM(enrollmentId) FROM user_label").use { c ->
                assertTrue(c.moveToNext()); assertEquals(3,c.getInt(0)); assertEquals(0,c.getInt(1))
            }
        } finally { db.close() }
    }

    @Test fun uniqueLocalRootsAreOwned_butGapsOrphansAndOldPackagesAreRetainedAndExcluded() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "ownership-v7.db"
        MigrationTestKit.createDatabase(context, name, 7) { raw ->
            raw.execSQL("INSERT INTO participant VALUES (1,'B',300,NULL,300,0,2)")
            raw.execSQL("INSERT INTO participant_history VALUES (1,'A',100,NULL,100,0,200,'END',1)")
            for ((id, created) in listOf(1 to 150, 2 to 250, 3 to 350)) {
                raw.execSQL("INSERT INTO user_label (id,type,startUtcMs,valueJson,createdUtcMs,updatedUtcMs,deleted,source) VALUES ($id,'LH_TEST',120,'{}',$created,$created,0,'USER')")
            }
            raw.execSQL("INSERT INTO export_record VALUES (1,250,0,500,'old.rce',10,'hash','old.rce',NULL,NULL,'EXPORTED',2)")
            raw.execSQL("INSERT INTO export_record VALUES (2,350,100,200,'historical-A.rce',10,'hashA','historical-A.rce',NULL,NULL,'NONE',1)")
            raw.execSQL("INSERT INTO attachment VALUES (1,'LABEL',1,'LH_PHOTO','image/jpeg','retained.enc','photo-hash',1,1,1,1,150,NULL,150,160,NULL,0)")
        }
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            val columns = sql.query("PRAGMA table_info(user_label)").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
            }
            assertTrue("labels need permanent enrollment ownership", "enrollmentId" in columns)
            sql.query("SELECT enrollmentId FROM user_label ORDER BY id").use { c ->
                assertTrue(c.moveToNext()); assertEquals(1L, c.getLong(0))
                assertTrue(c.moveToNext()); assertEquals(0L, c.getLong(0))
                assertTrue(c.moveToNext()); assertEquals(2L, c.getLong(0))
            }
            sql.query("SELECT enrollmentId,uploadStatus,savedPath FROM export_record ORDER BY id").use { c ->
                assertTrue(c.moveToNext()); assertEquals(0L, c.getLong(0))
                assertEquals("NEEDS_REEXPORT", c.getString(1)); assertEquals("old.rce", c.getString(2))
                assertTrue(c.moveToNext()); assertEquals(1L,c.getLong(0))
                assertEquals("NEEDS_REEXPORT",c.getString(1)); assertEquals("historical-A.rce",c.getString(2))
            }
            sql.query("SELECT enrollmentId,path,exportedUtcMs,purgedUtcMs FROM attachment").use { c ->
                assertTrue(c.moveToNext()); assertEquals(1L,c.getLong(0)); assertEquals("retained.enc",c.getString(1))
                assertTrue(c.isNull(2)); assertTrue(c.isNull(3))
            }
        } finally { db.close() }
    }
}
