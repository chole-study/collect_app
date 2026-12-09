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
import javax.inject.Singleton

/**
 * standardRelease：Participant/Sample/Label 走 `:core:db`，Export 走 `:feature:export`，
 * Device/Sync/PreExportSync 走 `:core:sync`（WP4 接线），这里只补 MetricsRepository。
 */
@Module
@InstallIn(SingletonComponent::class)
object RepositoryModule {

    @Provides @Singleton
    fun metrics(samples: SampleRepository, labels: LabelRepository, devices: DeviceRepository, zone: java.time.ZoneId): MetricsRepository =
        DefaultMetricsRepository(samples, labels, devices, zone)
}
