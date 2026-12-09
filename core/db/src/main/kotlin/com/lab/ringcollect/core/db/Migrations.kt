package com.lab.ringcollect.core.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** D7：sync_cursor 增加 acked 列（persisted/acked 双游标）。 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sync_cursor ADD COLUMN ackedValue TEXT")
    }
}

/** D9 #1/#3（WP4）：`capture_manifest`（Oura 采集包幂等键）与 `participant_history`（已结束的入组）。 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `capture_manifest` (`sha256` TEXT NOT NULL, `importedUtcMs` INTEGER NOT NULL, PRIMARY KEY(`sha256`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `participant_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`code` TEXT NOT NULL, `consentAtUtcMs` INTEGER NOT NULL, `serverUrl` TEXT, " +
                "`enrolledAtUtcMs` INTEGER NOT NULL, `showCyclePrediction` INTEGER NOT NULL, " +
                "`endedAtUtcMs` INTEGER NOT NULL, `endReason` TEXT NOT NULL)",
        )
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE participant ADD COLUMN showCyclePrediction INTEGER NOT NULL DEFAULT 0",
        )
    }
}

/**
 * D10 #2（v6）：入组序号 enrollmentId，用来把上传令牌 / 研究密钥 / 导出记录按入组分开。
 * 现有入组：已结束的按 participant_history.id 顺序编号 1..n，当前入组 = n+1；导出记录按创建时间归到当时有效的入组。
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE participant_history ADD COLUMN enrollmentId INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE participant_history SET enrollmentId = id")
        db.execSQL("ALTER TABLE participant ADD COLUMN enrollmentId INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE participant SET enrollmentId = (SELECT COUNT(*) FROM participant_history) + 1")
        db.execSQL("ALTER TABLE export_record ADD COLUMN enrollmentId INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "UPDATE export_record SET enrollmentId = COALESCE(" +
                "(SELECT h.enrollmentId FROM participant_history h WHERE export_record.createdUtcMs >= h.enrolledAtUtcMs " +
                "AND export_record.createdUtcMs <= h.endedAtUtcMs LIMIT 1), " +
                "(SELECT p.enrollmentId FROM participant p LIMIT 1), 0)",
        )
    }
}

/** D10 #4：sync_session 增加坏 ZIP 的结构化原因（reason_code + 文件名）。 */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sync_session ADD COLUMN reasonCode TEXT")
        db.execSQL("ALTER TABLE sync_session ADD COLUMN reasonFile TEXT")
    }
}

/**
 * D13（v7）：三模块数据模型（PRD v1 §9）。新增 collection_session、activity_type_catalog、attachment、ring_session_mark，
 * user_label 增加 sessionId / source / tzOffsetMin。纯加法，旧数据不动；不使用 fallbackToDestructiveMigration。
 */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `collection_session` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`sessionUuid` TEXT NOT NULL, `ringSessionId` INTEGER NOT NULL, `kind` TEXT NOT NULL, " +
                "`activityTypeId` INTEGER, `catalogVersion` INTEGER, `startUtcMs` INTEGER NOT NULL, `endUtcMs` INTEGER, " +
                "`startTzOffsetMin` INTEGER NOT NULL, `endTzOffsetMin` INTEGER, `nightLocalDate` TEXT, " +
                "`sourceStart` TEXT NOT NULL, `sourceEnd` TEXT, `status` TEXT NOT NULL, `endReason` TEXT, " +
                "`ringProfile` TEXT NOT NULL, `ringMarkStartState` TEXT NOT NULL, `ringMarkEndState` TEXT NOT NULL, " +
                "`ringMarkStartRingTsS` INTEGER, `ringMarkEndRingTsS` INTEGER, `ringMarkStartSeq` INTEGER, `ringMarkEndSeq` INTEGER, " +
                "`maxDurationMin` INTEGER NOT NULL, `batteryStartPct` INTEGER, `batteryEndPct` INTEGER, " +
                "`rpeScale` TEXT, `rpe` INTEGER, `flagsJson` TEXT NOT NULL, `markRetryCount` INTEGER NOT NULL, `note` TEXT, " +
                "`createdUtcMs` INTEGER NOT NULL, `updatedUtcMs` INTEGER NOT NULL, `deleted` INTEGER NOT NULL)",
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_collection_session_sessionUuid` ON `collection_session` (`sessionUuid`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_collection_session_ringSessionId` ON `collection_session` (`ringSessionId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_collection_session_kind_startUtcMs` ON `collection_session` (`kind`, `startUtcMs`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_collection_session_nightLocalDate` ON `collection_session` (`nightLocalDate`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `activity_type_catalog` (`catalogVersion` INTEGER NOT NULL, `activityTypeId` INTEGER NOT NULL, " +
                "`nameZh` TEXT NOT NULL, `nameEn` TEXT NOT NULL, `compendiumCode` TEXT NOT NULL, `compendiumEdition` TEXT NOT NULL, " +
                "`metNominal` REAL NOT NULL, `wearFeasibility` TEXT NOT NULL, `wearHintZh` TEXT, `streamsRequiredJson` TEXT NOT NULL, " +
                "`accRateHzMin` INTEGER NOT NULL, `minDurationSRecommended` INTEGER NOT NULL, `maxDurationMin` INTEGER NOT NULL, " +
                "`ringProfile` TEXT NOT NULL, `v1Enabled` INTEGER NOT NULL, `priorityRank` INTEGER, `deprecatedInVersion` INTEGER, " +
                "PRIMARY KEY(`catalogVersion`, `activityTypeId`))",
        )

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `attachment` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ownerType` TEXT NOT NULL, " +
                "`ownerId` INTEGER NOT NULL, `kind` TEXT NOT NULL, `mime` TEXT NOT NULL, `path` TEXT NOT NULL, `sha256` TEXT NOT NULL, " +
                "`bytes` INTEGER NOT NULL, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL, `exifStripped` INTEGER NOT NULL, " +
                "`capturedUtcMs` INTEGER NOT NULL, `qualityFlag` TEXT, `createdUtcMs` INTEGER NOT NULL, `exportedUtcMs` INTEGER, " +
                "`purgedUtcMs` INTEGER, `deleted` INTEGER NOT NULL)",
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_attachment_path` ON `attachment` (`path`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_attachment_ownerType_ownerId` ON `attachment` (`ownerType`, `ownerId`)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ring_session_mark` (`deviceId` INTEGER NOT NULL, `recordSeq` INTEGER NOT NULL, " +
                "`ringTsS` INTEGER NOT NULL, `markKind` TEXT NOT NULL, `sessionKind` TEXT NOT NULL, `ringSessionId` INTEGER NOT NULL, " +
                "`activityTypeId` INTEGER, `userTsS` INTEGER, `endReason` INTEGER, `flags` INTEGER NOT NULL, " +
                "PRIMARY KEY(`deviceId`, `recordSeq`))",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_ring_session_mark_ringSessionId` ON `ring_session_mark` (`ringSessionId`)")

        db.execSQL("ALTER TABLE user_label ADD COLUMN sessionId INTEGER")
        db.execSQL("ALTER TABLE user_label ADD COLUMN source TEXT NOT NULL DEFAULT 'USER'")
        db.execSQL("ALTER TABLE user_label ADD COLUMN tzOffsetMin INTEGER")
    }
}