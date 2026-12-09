package com.lab.ringcollect.core.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Preserve historical zero timestamps verbatim. They remain ineligible until an explicit action. */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE participant ADD COLUMN consentVersion TEXT NOT NULL DEFAULT ''")
        db.execSQL("ALTER TABLE participant_history ADD COLUMN consentVersion TEXT NOT NULL DEFAULT ''")
    }
}
