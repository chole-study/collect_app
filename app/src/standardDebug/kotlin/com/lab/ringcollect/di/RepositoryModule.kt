package com.lab.ringcollect.di

import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.MetricsRepository
import com.lab.ringcollect.core.model.repo.SampleRepository
import com.lab.ringcollect.feature.metrics.DefaultMetricsRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.ZoneId
import javax.inject.Singleton

/**
 * debug 包：standardDebug：全部走真实绑定（演示变体 demo 另有一套，见 app/src/demo）：
 * - ParticipantRepository / SampleRepository / LabelRepository：`:core:db`（DbBindModule）
 * - ExportController：`:feature:export`（ExportBindModule）
 * - DeviceRepository / SyncController / PreExportSync：`:core:sync`（SyncBindingsModule）
 * - MetricsRepository：[DefaultMetricsRepository]，ZoneId 由 DbModule 统一注入（D6 第 6 条）
 */
@Module
@InstallIn(SingletonComponent::class)
object RepositoryModule {

    @Provides
    @Singleton
    fun provideMetricsRepository(
        samples: SampleRepository,
        labels: LabelRepository,
        devices: DeviceRepository,
        zone: ZoneId,
    ): MetricsRepository = DefaultMetricsRepository(samples, labels, devices, zone)
}
