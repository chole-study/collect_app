package com.lab.ringcollect.core.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Old custom rows have no trustworthy creation provenance; retain them as unknown. */
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE activity_type_catalog ADD COLUMN enrollmentId INTEGER NOT NULL DEFAULT 0")
    }
}
