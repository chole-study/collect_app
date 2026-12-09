package com.lab.ringcollect.core.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase
import com.lab.ringcollect.core.db.dao.ActivityTypeDao
import com.lab.ringcollect.core.db.dao.AttachmentDao
import com.lab.ringcollect.core.db.dao.CollectionSessionDao
import com.lab.ringcollect.core.db.dao.RingSessionMarkDao
import com.lab.ringcollect.core.db.dao.CaptureFileDao
import com.lab.ringcollect.core.db.dao.CaptureManifestDao
import com.lab.ringcollect.core.db.dao.ParticipantHistoryDao
import com.lab.ringcollect.core.db.dao.DeviceDao
import com.lab.ringcollect.core.db.dao.ExportRecordDao
import com.lab.ringcollect.core.db.dao.LabelDao
import com.lab.ringcollect.core.db.dao.ParticipantDao
import com.lab.ringcollect.core.db.dao.RawPacketDao
import com.lab.ringcollect.core.db.dao.SampleDao
import com.lab.ringcollect.core.db.dao.SyncCursorDao
import com.lab.ringcollect.core.db.dao.SyncSessionDao
import com.lab.ringcollect.core.db.dao.WaveformFileDao
import com.lab.ringcollect.core.db.entity.ActivityTypeEntity
import com.lab.ringcollect.core.db.entity.AttachmentEntity
import com.lab.ringcollect.core.db.entity.CollectionSessionEntity
import com.lab.ringcollect.core.db.entity.RingSessionMarkEntity
import com.lab.ringcollect.core.db.entity.CaptureFileEntity
import com.lab.ringcollect.core.db.entity.CaptureManifestEntity
import com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity
import com.lab.ringcollect.core.db.entity.DeviceEntity
import com.lab.ringcollect.core.db.entity.ExportRecordEntity
import com.lab.ringcollect.core.db.entity.ParticipantEntity
import com.lab.ringcollect.core.db.entity.RawPacketEntity
import com.lab.ringcollect.core.db.entity.SampleEntity
import com.lab.ringcollect.core.db.entity.SyncCursorEntity
import com.lab.ringcollect.core.db.entity.SyncSessionEntity
import com.lab.ringcollect.core.db.entity.UserLabelEntity
import com.lab.ringcollect.core.db.entity.WaveformFileEntity

@Database(
    entities = [
        ParticipantEntity::class,
        DeviceEntity::class,
        SyncSessionEntity::class,
        SyncCursorEntity::class,
        RawPacketEntity::class,
        SampleEntity::class,
        UserLabelEntity::class,
        WaveformFileEntity::class,
        CaptureFileEntity::class,
        ExportRecordEntity::class,
        CaptureManifestEntity::class,
        ParticipantHistoryEntity::class,
        CollectionSessionEntity::class,
        ActivityTypeEntity::class,
        AttachmentEntity::class,
        RingSessionMarkEntity::class,
        com.lab.ringcollect.core.db.entity.EnrollmentDeviceEntity::class,
    ],
    version = 10,
    exportSchema = true,
)
@TypeConverters(DbConverters::class)
abstract class RingCollectDatabase : RoomDatabase() {
    abstract fun participantDao(): ParticipantDao
    abstract fun deviceDao(): DeviceDao
    abstract fun enrollmentDeviceDao(): com.lab.ringcollect.core.db.dao.EnrollmentDeviceDao
    abstract fun rawPacketDao(): RawPacketDao
    abstract fun sampleDao(): SampleDao
    abstract fun labelDao(): LabelDao
    abstract fun syncCursorDao(): SyncCursorDao
    abstract fun syncSessionDao(): SyncSessionDao
    abstract fun captureFileDao(): CaptureFileDao
    abstract fun waveformFileDao(): WaveformFileDao
    abstract fun exportRecordDao(): ExportRecordDao
    abstract fun captureManifestDao(): CaptureManifestDao
    abstract fun participantHistoryDao(): ParticipantHistoryDao
    abstract fun collectionSessionDao(): CollectionSessionDao
    abstract fun activityTypeDao(): ActivityTypeDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun ringSessionMarkDao(): RingSessionMarkDao

    companion object {
        fun enableWalOnOpen(db: SupportSQLiteDatabase) {
            // This PRAGMA returns a row; Android rejects it through execSQL.
            db.query("PRAGMA journal_mode=WAL").use { it.moveToFirst() }
        }
    }
}
