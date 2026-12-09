package com.lab.ringcollect.core.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals

/**
 * 迁移测试公用：用导出的 `<version>.json` 建出真正的旧版本数据库文件（含旧数据），再由测试带着迁移链让 Room 打开它。
 * Room 迁移后会按新 schema 逐表校验，列/类型/主键/索引不一致会直接抛异常。
 */
object MigrationTestKit {
    fun schemaFile(version: Int) =
        File("schemas/com.lab.ringcollect.core.db.RingCollectDatabase/$version.json")

    fun createDatabase(context: Context, name: String, version: Int, seed: (SQLiteDatabase) -> Unit = {}) {
        val json = JSONObject(schemaFile(version).readText(Charsets.UTF_8)).getJSONObject("database")
        assertEquals(version, json.getInt("version"))
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        file.delete()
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
            seed(raw)
            raw.execSQL("PRAGMA user_version = $version")
            raw.setTransactionSuccessful()
        } finally {
            raw.endTransaction()
        }
        raw.close()
    }
}
