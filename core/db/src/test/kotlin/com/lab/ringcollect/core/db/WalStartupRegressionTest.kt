package com.lab.ringcollect.core.db

import android.content.Context
import android.database.MatrixCursor
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.di.DatabaseProviderModule
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class WalStartupRegressionTest {
    @Test fun resultReturningPragmaUsesQueryAndClosesCursor() {
        val cursor = MatrixCursor(arrayOf("journal_mode")).apply { addRow(arrayOf("wal")) }
        var queried = false
        val db = Proxy.newProxyInstance(SupportSQLiteDatabase::class.java.classLoader,
            arrayOf(SupportSQLiteDatabase::class.java)) { _, method, args ->
            when (method.name) {
                "execSQL" -> throw SQLiteException("Queries can be performed using SQLiteDatabase query or rawQuery methods only.")
                "query" -> {
                    assertEquals("PRAGMA journal_mode=WAL", args!![0])
                    queried = true
                    cursor
                }
                else -> error("Unexpected database operation: ${method.name}")
            }
        } as SupportSQLiteDatabase
        RingCollectDatabase.enableWalOnOpen(db)
        assertTrue(queried)
        assertEquals(0, cursor.position)
        assertTrue(cursor.isClosed)
    }

    @Test fun productionProviderCanOpenAndReopenFileDatabaseInWalMode() {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("ring_collect.db") // Robolectric sandbox only, never the phone.
        try {
            repeat(2) {
                val room = DatabaseProviderModule.provideDatabase(context)
                try {
                    val sqlite = room.openHelper.writableDatabase
                    sqlite.query("PRAGMA journal_mode").use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals("wal", cursor.getString(0).lowercase())
                    }
                    sqlite.query("SELECT COUNT(*) FROM sqlite_master").use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertTrue(cursor.getLong(0) > 0)
                    }
                } finally { room.close() }
            }
        } finally {
            context.deleteDatabase("ring_collect.db")
        }
    }
}
