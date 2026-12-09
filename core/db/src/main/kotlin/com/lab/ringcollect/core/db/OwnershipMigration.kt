package com.lab.ringcollect.core.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Permanent provenance. Missing evidence is retained as owner zero, never guessed. */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for (table in listOf("sync_session", "raw_packet", "user_label", "collection_session", "attachment", "waveform_file", "capture_file", "sync_cursor")) {
            db.execSQL("ALTER TABLE $table ADD COLUMN enrollmentId INTEGER NOT NULL DEFAULT 0")
        }
        db.execSQL("ALTER TABLE capture_file ADD COLUMN exportEligible INTEGER NOT NULL DEFAULT 0")
        db.execSQL("DROP INDEX index_raw_packet_deviceId_kind_deviceTs_payload")
        db.execSQL("CREATE UNIQUE INDEX index_raw_packet_enrollmentId_deviceId_kind_deviceTs_payload ON raw_packet(enrollmentId,deviceId,kind,deviceTs,payload)")
        db.execSQL("CREATE TABLE sample_v8 (deviceId INTEGER NOT NULL,metric TEXT NOT NULL,tsUtcMs INTEGER NOT NULL,seq INTEGER NOT NULL,value REAL,value2 REAL,endUtcMs INTEGER,quality INTEGER,source TEXT NOT NULL,rawPacketId INTEGER,extraJson TEXT,enrollmentId INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(enrollmentId,deviceId,metric,tsUtcMs,seq))")
        db.execSQL("INSERT INTO sample_v8 SELECT deviceId,metric,tsUtcMs,seq,value,value2,endUtcMs,quality,source,rawPacketId,extraJson,0 FROM sample")
        db.execSQL("DROP TABLE sample")
        db.execSQL("ALTER TABLE sample_v8 RENAME TO sample")
        db.execSQL("CREATE INDEX index_sample_metric_tsUtcMs ON sample(metric,tsUtcMs)")
        db.execSQL("CREATE TABLE ring_session_mark_v8 (deviceId INTEGER NOT NULL,recordSeq INTEGER NOT NULL,ringTsS INTEGER NOT NULL,markKind TEXT NOT NULL,sessionKind TEXT NOT NULL,ringSessionId INTEGER NOT NULL,activityTypeId INTEGER,userTsS INTEGER,endReason INTEGER,flags INTEGER NOT NULL,enrollmentId INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(enrollmentId,deviceId,recordSeq))")
        db.execSQL("INSERT INTO ring_session_mark_v8 SELECT deviceId,recordSeq,ringTsS,markKind,sessionKind,ringSessionId,activityTypeId,userTsS,endReason,flags,0 FROM ring_session_mark")
        db.execSQL("DROP TABLE ring_session_mark")
        db.execSQL("ALTER TABLE ring_session_mark_v8 RENAME TO ring_session_mark")
        db.execSQL("CREATE INDEX index_ring_session_mark_ringSessionId ON ring_session_mark(ringSessionId)")
        db.execSQL("CREATE TABLE capture_manifest_v8 (sha256 TEXT NOT NULL,importedUtcMs INTEGER NOT NULL,enrollmentId INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(enrollmentId,sha256))")
        db.execSQL("INSERT INTO capture_manifest_v8 SELECT sha256,importedUtcMs,0 FROM capture_manifest")
        db.execSQL("DROP TABLE capture_manifest")
        db.execSQL("ALTER TABLE capture_manifest_v8 RENAME TO capture_manifest")
        db.execSQL("CREATE TABLE enrollment_device (enrollmentId INTEGER NOT NULL,deviceId INTEGER NOT NULL,ringType TEXT NOT NULL,mac TEXT NOT NULL,serial TEXT,model TEXT,firmware TEXT,adNamePrefix TEXT,deviceCode TEXT,boundAtUtcMs INTEGER NOT NULL,unboundAtUtcMs INTEGER,PRIMARY KEY(enrollmentId,deviceId))")

        db.execSQL("CREATE TEMP TABLE fa1_life(e INTEGER NOT NULL,start INTEGER NOT NULL,finish INTEGER NOT NULL)")
        db.execSQL("INSERT INTO fa1_life SELECT enrollmentId,enrolledAtUtcMs,endedAtUtcMs FROM participant_history")
        db.execSQL("INSERT INTO fa1_life SELECT enrollmentId,enrolledAtUtcMs,9223372036854775807 FROM participant")
        // Reject the complete lifecycle if duplicated, invalid or overlapping another lifecycle.
        db.execSQL("CREATE TEMP TABLE fa1_valid AS SELECT a.* FROM fa1_life a WHERE a.e>0 AND a.start>0 AND a.finish>a.start AND (SELECT COUNT(*) FROM fa1_life b WHERE b.e=a.e)=1 AND NOT EXISTS(SELECT 1 FROM fa1_life b WHERE b.rowid!=a.rowid AND b.start<a.finish AND b.finish>a.start)")
        fun ownerAt(time: String) = "(SELECT MIN(e) FROM fa1_valid WHERE $time>=start AND $time<finish)"
        fun uniqueAt(time: String) = "(SELECT COUNT(*) FROM fa1_valid WHERE $time>=start AND $time<finish)=1"
        db.execSQL("UPDATE user_label SET enrollmentId=${ownerAt("createdUtcMs")} WHERE sessionId IS NULL AND ${uniqueAt("createdUtcMs")}")
        db.execSQL("UPDATE collection_session SET enrollmentId=${ownerAt("createdUtcMs")} WHERE sourceStart IN ('USER','APP','BACKFILL') AND ${uniqueAt("createdUtcMs")}")
        val syncMatch = "startedUtcMs>=start AND startedUtcMs<finish AND ((endedUtcMs IS NOT NULL AND endedUtcMs>=startedUtcMs AND endedUtcMs<finish) OR (endedUtcMs IS NULL AND finish=9223372036854775807))"
        db.execSQL("UPDATE sync_session SET enrollmentId=(SELECT MIN(e) FROM fa1_valid WHERE $syncMatch) WHERE (SELECT COUNT(*) FROM fa1_valid WHERE $syncMatch)=1")
        // v7 could parse A's pending archive or receive A's accumulated history during B's sync.
        // Without a source relationship, task time is not data ownership. Only the first, sole
        // lifecycle's direct XALGO source can be recovered; legacy capture/derived input stays unknown.
        db.execSQL("UPDATE raw_packet SET enrollmentId=COALESCE((SELECT s.enrollmentId FROM sync_session s JOIN device d ON d.id=s.deviceId WHERE s.id=raw_packet.sessionId AND s.deviceId=raw_packet.deviceId AND s.enrollmentId>0 AND d.ringType='XALGO' AND (SELECT COUNT(*) FROM fa1_life)=1 AND (SELECT COUNT(*) FROM fa1_valid)=1),0)")
        db.execSQL("UPDATE sample SET enrollmentId=COALESCE((SELECT r.enrollmentId FROM raw_packet r WHERE r.id=sample.rawPacketId AND r.deviceId=sample.deviceId AND r.enrollmentId>0),0)")
        // Device type is physical/stable; historical identifiers are unavailable and stay blank.
        db.execSQL("INSERT OR IGNORE INTO enrollment_device SELECT s.enrollmentId,d.id,d.ringType,'',NULL,NULL,NULL,NULL,NULL,0,NULL FROM sync_session s JOIN device d ON d.id=s.deviceId WHERE s.enrollmentId>0")
        db.execSQL("UPDATE user_label SET enrollmentId=COALESCE((SELECT s.enrollmentId FROM collection_session s WHERE s.id=user_label.sessionId AND s.enrollmentId>0 AND s.enrollmentId=${ownerAt("user_label.createdUtcMs")} AND ${uniqueAt("user_label.createdUtcMs")}),0) WHERE sessionId IS NOT NULL")
        db.execSQL("UPDATE attachment SET enrollmentId=COALESCE(CASE ownerType WHEN 'LABEL' THEN (SELECT l.enrollmentId FROM user_label l WHERE l.id=attachment.ownerId) WHEN 'SESSION' THEN (SELECT s.enrollmentId FROM collection_session s WHERE s.id=attachment.ownerId) END,0) WHERE ${uniqueAt("attachment.createdUtcMs")} AND COALESCE(CASE ownerType WHEN 'LABEL' THEN (SELECT l.enrollmentId FROM user_label l WHERE l.id=attachment.ownerId) WHEN 'SESSION' THEN (SELECT s.enrollmentId FROM collection_session s WHERE s.id=attachment.ownerId) END,0)=${ownerAt("attachment.createdUtcMs")}")
        // Legacy marks and files lack trustworthy device/source/committed-length evidence.
        // Do not infer serial snapshots from today's mutable device metadata.
        db.execSQL("UPDATE export_record SET uploadStatus='NEEDS_REEXPORT'")
        // A historical enrollment can be exported while another enrollment is current.
        // Preserve a verifiable original target; never reassign a package using its creation date.
        db.execSQL("UPDATE export_record SET enrollmentId=0 WHERE NOT EXISTS(SELECT 1 FROM fa1_valid i WHERE i.e=export_record.enrollmentId AND export_record.rangeStartUtcMs>=i.start AND export_record.rangeEndUtcMs>=export_record.rangeStartUtcMs AND export_record.rangeEndUtcMs<=i.finish AND export_record.createdUtcMs>=export_record.rangeEndUtcMs)")
        db.execSQL("UPDATE attachment SET exportedUtcMs=NULL WHERE purgedUtcMs IS NULL")
        db.execSQL("DROP TABLE fa1_valid")
        db.execSQL("DROP TABLE fa1_life")
    }
}
