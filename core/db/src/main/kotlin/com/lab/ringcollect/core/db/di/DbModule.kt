package com.lab.ringcollect.core.db.di

import android.content.Context
import androidx.room.Room
import com.lab.ringcollect.core.db.MIGRATION_1_2
import com.lab.ringcollect.core.db.MIGRATION_2_3
import com.lab.ringcollect.core.db.MIGRATION_3_4
import com.lab.ringcollect.core.db.MIGRATION_4_5
import com.lab.ringcollect.core.db.MIGRATION_5_6
import com.lab.ringcollect.core.db.MIGRATION_6_7
import com.lab.ringcollect.core.db.MIGRATION_7_8
import com.lab.ringcollect.core.db.MIGRATION_9_10
import com.lab.ringcollect.core.db.MIGRATION_8_9
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.repo.RoomLabelRepository
import com.lab.ringcollect.core.db.repo.RoomParticipantRepository
import com.lab.ringcollect.core.db.repo.RoomSampleRepository
import com.lab.ringcollect.core.db.repo.RoomSyncIngestRepository
import com.lab.ringcollect.core.db.security.AndroidResearchKeyStore
import com.lab.ringcollect.core.db.security.AndroidUploadTokenStore
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.SampleRepository
import com.lab.ringcollect.core.model.repo.SyncIngestRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.time.ZoneId
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseProviderModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): RingCollectDatabase =
        Room.databaseBuilder(context, RingCollectDatabase::class.java, "ring_collect.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10)
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                    RingCollectDatabase.enableWalOnOpen(db)
                }
            })
            .build()

    @Provides
    @Singleton
    fun provideZoneId(): ZoneId = ZoneId.systemDefault()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DbBindModule {
    @Binds @Singleton abstract fun referencePairingStore(impl: com.lab.ringcollect.core.db.security.AndroidReferencePairingStore): com.lab.ringcollect.core.model.repo.ReferencePairingStore
    @Binds @Singleton abstract fun participant(impl: RoomParticipantRepository): ParticipantRepository
    @Binds @Singleton abstract fun samples(impl: RoomSampleRepository): SampleRepository
    @Binds @Singleton abstract fun labels(impl: RoomLabelRepository): LabelRepository
    @Binds @Singleton abstract fun sessions(impl: com.lab.ringcollect.core.db.repo.RoomSessionRepository): com.lab.ringcollect.core.model.repo.SessionRepository
    @Binds @Singleton abstract fun attachments(impl: com.lab.ringcollect.core.db.repo.RoomAttachmentRepository): com.lab.ringcollect.core.model.repo.AttachmentRepository
    @Binds @Singleton abstract fun attachmentFiles(impl: com.lab.ringcollect.core.db.repo.EncryptedAttachmentFileStore): com.lab.ringcollect.core.db.repo.AttachmentFileStore
    @Binds @Singleton abstract fun ingest(impl: RoomSyncIngestRepository): SyncIngestRepository
    @Binds @Singleton abstract fun uploadTokenStore(impl: AndroidUploadTokenStore): UploadTokenStore
    @Binds @Singleton abstract fun researchKeyStore(impl: AndroidResearchKeyStore): ResearchKeyStore
}
