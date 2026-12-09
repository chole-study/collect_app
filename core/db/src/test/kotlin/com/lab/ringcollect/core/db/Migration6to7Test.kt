package com.lab.ringcollect.core.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.model.LabelSource
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.ActivityCatalogV2
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.db.repo.RoomLabelRepository
import com.lab.ringcollect.core.db.repo.RoomSessionRepository
import com.lab.ringcollect.core.model.repo.UserLabel
import com.lab.ringcollect.core.model.session.NewSession
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 6 → 7（D13）：新增 collection_session / activity_type_catalog / attachment / ring_session_mark，user_label 增加 sessionId / source / tzOffsetMin。
 * 用 v6 的 schema JSON 建出真实旧库并塞入旧标签，再让 Room 带迁移链打开并按新 schema 逐表校验。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class Migration6to7Test {

    private val chain = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)

    @Test
    fun migration67Defined() {
        assertEquals(6, MIGRATION_6_7.startVersion)
        assertEquals(7, MIGRATION_6_7.endVersion)
    }

    @Test
    fun oldLabelsSurvive_withDefaults_andNewTablesAreUsable() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "mig-6-7.db"
        MigrationTestKit.createDatabase(context, name, 6) { raw ->
            raw.execSQL(
                "INSERT INTO user_label (id, type, startUtcMs, endUtcMs, localDate, valueJson, createdUtcMs, updatedUtcMs, deleted) " +
                    "VALUES (1, 'PERIOD', 1000, NULL, '2026-11-01', '{\"flow\":\"medium\"}', 1000, 1000, 0)",
            )
            raw.execSQL(
                "INSERT INTO user_label (id, type, startUtcMs, endUtcMs, localDate, valueJson, createdUtcMs, updatedUtcMs, deleted) " +
                    "VALUES (2, 'SLEEP_DIARY', 2000, NULL, '2026-11-02', '{\"quality\":3}', 2000, 2000, 1)",
            )
        }
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(*chain).allowMainThreadQueries().build()
        try {
            val dao = db.labelDao()
            val old = dao.getById(1)!!
            assertEquals("PERIOD", old.type.name)
            assertNull(old.sessionId)
            assertEquals(LabelSource.USER, old.source)
            assertNull(old.tzOffsetMin)
            assertTrue(dao.getById(2)!!.deleted)

            // 新表可用：会话、分类目录种子、标签挂会话
            db.participantDao().insert(com.lab.ringcollect.core.db.entity.ParticipantEntity(code="SYNTHETIC",consentAtUtcMs=1,serverUrl=null,enrolledAtUtcMs=1,enrollmentId=1))
            val sessions = RoomSessionRepository(db)
            assertEquals(ActivityCatalogV1.all.size + ActivityCatalogV2.all.size, sessions.activityCatalog().size)
            val new = NewSession(
                enrollmentId = 1,
                kind = SessionKind.SLEEP, startUtcMs = 5000, startTzOffsetMin = 480, maxDurationMin = 840,
                sourceStart = SessionSource.USER,
            )
            val inserted = sessions.insertActive(new) as com.lab.ringcollect.core.model.repo.InsertSessionResult.Inserted
            val labels = RoomLabelRepository(db)
            labels.upsert(
                UserLabel(
                    enrollmentId = 1,
                    type = LabelType.SLEEP_DIARY, startUtcMs = 6000, localDate = "2026-11-12", valueJson = "{}",
                    createdUtcMs = 6000, updatedUtcMs = 6000, sessionId = inserted.session.id,
                    source = LabelSource.BACKFILL, tzOffsetMin = 480,
                ),
            )
            val forSession = labels.forSession(inserted.session.id).first()
            assertEquals(1, forSession.size)
            assertEquals(LabelSource.BACKFILL, forSession[0].source)
            assertNotNull(forSession[0].tzOffsetMin)
        } finally {
            db.close()
        }
    }

    @Test
    fun emptyV6DatabaseMigratesCleanly() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "mig-6-7-empty.db"
        MigrationTestKit.createDatabase(context, name, 6)
        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(*chain).allowMainThreadQueries().build()
        try {
            assertNull(RoomSessionRepository(db).active())
            assertEquals(0, RoomSessionRepository(db).allForExport().size)
        } finally {
            db.close()
        }
    }
}
