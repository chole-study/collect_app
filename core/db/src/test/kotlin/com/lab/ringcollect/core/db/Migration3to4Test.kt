package com.lab.ringcollect.core.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 3 → 4：新增 `capture_manifest`、`participant_history`。
 *
 * 做法：用导出的 `3.json` 建出一个真正的 v3 数据库文件（含旧数据），再让 Room 带着迁移链打开它——
 * Room 迁移后会按 v4 的 schema 逐表校验，列/类型/主键不一致会直接抛异常。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class Migration3to4Test {

    @Test
    fun migrationDefined() {
        assertEquals(3, MIGRATION_3_4.startVersion)
        assertEquals(4, MIGRATION_3_4.endVersion)
    }

    private fun schemaFile(version: Int) =
        File("schemas/com.lab.ringcollect.core.db.RingCollectDatabase/$version.json")

    private fun createV3Database(context: Context, name: String) {
        val json = JSONObject(schemaFile(3).readText(Charsets.UTF_8)).getJSONObject("database")
        assertEquals(3, json.getInt("version"))
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        val raw = SQLiteDatabase.openOrCreateDatabase(file, null)
        raw.beginTransaction()
        try {
            val entities = json.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                raw.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices")
                if (indices != null) {
                    for (k in 0 until indices.length()) {
                        raw.execSQL(indices.getJSONObject(k).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
            }
            val setup = json.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) raw.execSQL(setup.getString(i))
            // 一个已经存在的设备行：迁移后必须还在
            raw.execSQL(
                "INSERT INTO device (id, ringType, mac, serial, model, firmware, adNamePrefix, deviceCode, boundAtUtcMs, unboundAtUtcMs) " +
                    "VALUES (1, 'XALGO', 'C0:2E:84:32:05:65', NULL, NULL, NULL, NULL, 'X1', 100, NULL)",
            )
            raw.execSQL("PRAGMA user_version = 3")
            raw.setTransactionSuccessful()
        } finally {
            raw.endTransaction()
        }
        raw.close()
    }

    @Test
    fun migratesV3ToV4_keepsExistingRows_andNewTablesPassRoomValidation() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "mig-3-4.db"
        createV3Database(context, name)

        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()
        try {
            // 触发打开 + 迁移 + schema 校验
            val devices = db.deviceDao().getBound()
            assertEquals(1, devices.size)
            assertEquals("C0:2E:84:32:05:65", devices.single().mac)
            assertNull(devices.single().unboundAtUtcMs)

            // 新表可用
            db.participantHistoryDao().insert(
                ParticipantHistoryEntity(
                    code = "P1", consentAtUtcMs = 1, serverUrl = null, enrolledAtUtcMs = 1,
                    showCyclePrediction = false, endedAtUtcMs = 2, endReason = "NO_UNEXPORTED_DATA",
                ),
            )
            assertEquals(1, db.participantHistoryDao().count())
            db.captureManifestDao().insert(com.lab.ringcollect.core.db.entity.CaptureManifestEntity("abc", 1))
            assertEquals(1, db.captureManifestDao().count("abc"))
        } finally {
            db.close()
        }
    }
}
