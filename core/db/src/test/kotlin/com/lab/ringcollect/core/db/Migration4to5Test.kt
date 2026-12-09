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
 * 4 → 5：`sync_session` 增加 `reasonCode`、`reasonFile`（D10 #4）。
 *
 * 做法：用导出的 `3.json` 建出一个真正的 v4 数据库文件（含旧数据），再让 Room 带着迁移链打开它——
 * Room 迁移后会按 v5 的 schema 逐表校验，列/类型/主键不一致会直接抛异常。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class Migration4to5Test {

    @Test
    fun migration45Defined() {
        assertEquals(4, MIGRATION_4_5.startVersion)
        assertEquals(5, MIGRATION_4_5.endVersion)
    }

    private fun schemaFile(version: Int) =
        File("schemas/com.lab.ringcollect.core.db.RingCollectDatabase/$version.json")

    private fun createV4Database(context: Context, name: String) {
        val json = JSONObject(schemaFile(4).readText(Charsets.UTF_8)).getJSONObject("database")
        assertEquals(4, json.getInt("version"))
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
            raw.execSQL(
                "INSERT INTO sync_session (id, deviceId, `trigger`, startedUtcMs, endedUtcMs, stageReached, error, complete, rawCount, sampleCount, batteryPct, firmware) " +
                    "VALUES (1, 1, 'MANUAL', 100, 200, NULL, NULL, 1, 0, 0, NULL, NULL)",
            )
            raw.execSQL("PRAGMA user_version = 4")
            raw.setTransactionSuccessful()
        } finally {
            raw.endTransaction()
        }
        raw.close()
    }

    @Test
    fun migratesV4ToV5_keepsSessions_andNewColumnsPassRoomValidation() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val name = "mig-4-5.db"
        createV4Database(context, name)

        val db = Room.databaseBuilder(context, RingCollectDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .allowMainThreadQueries()
            .build()
        try {
            // 触发打开 + 迁移 + schema 校验：旧数据还在
            val devices = db.deviceDao().getBound()
            assertEquals(1, devices.size)
            assertNull(devices.single().unboundAtUtcMs)
            val old = db.syncSessionDao().get(1)!!
            assertNull(old.reasonCode)
            assertNull(old.reasonFile)

            // 新列可读写
            db.syncSessionDao().update(old.copy(reasonCode = "HASH_MISMATCH", reasonFile = "capture_1.zip"))
            val updated = db.syncSessionDao().get(1)!!
            assertEquals("HASH_MISMATCH", updated.reasonCode)
            assertEquals("capture_1.zip", updated.reasonFile)
        } finally {
            db.close()
        }
    }
}
