package com.lab.ringcollect.feature.export.di

import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.feature.export.DownloadsExportSaver
import com.lab.ringcollect.feature.export.ExportSaver
import com.lab.ringcollect.feature.export.RoomExportController
import com.lab.ringcollect.feature.export.upload.DefaultUploadPreferences
import com.lab.ringcollect.feature.export.upload.UploadApiClient
import com.lab.ringcollect.feature.export.upload.UploadPreferences
import com.lab.ringcollect.feature.export.upload.UploadWorkScheduler
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ExportBindModule {
    @Binds @Singleton abstract fun exportController(impl: RoomExportController): ExportController
    @Binds @Singleton abstract fun exportSaver(impl: DownloadsExportSaver): ExportSaver
    @Binds @Singleton abstract fun uploadPreferences(impl: DefaultUploadPreferences): UploadPreferences
}

@Module
@InstallIn(SingletonComponent::class)
object ExportProviderModule {
    @Provides @Singleton fun uploadClient(): UploadApiClient = UploadApiClient()
}
