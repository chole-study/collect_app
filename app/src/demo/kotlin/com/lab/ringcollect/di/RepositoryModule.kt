package com.lab.ringcollect.di

import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.core.model.repo.LabelRepository
import com.lab.ringcollect.core.model.repo.MetricsRepository
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.SampleRepository
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.testing.replay.FakeRepositories
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.time.ZoneId
import javax.inject.Singleton

/**
 * demo 变体：**全部**仓库走 [FakeRepositories] 合成数据，不依赖 Room、BLE、同步、XALGO、Oura 导入的真实实现。
 * 入组流程（含"扫码"）走 [com.lab.ringcollect.testing.replay.FakeParticipantRepository]，不可能触发真实的 `bindXalgo`（D10 #7）。
 */
@Module
@InstallIn(SingletonComponent::class)
object RepositoryModule {

    @Provides fun referencePairingStore(): com.lab.ringcollect.core.model.repo.ReferencePairingStore =
        com.lab.ringcollect.core.model.repo.ReferencePairingStore.Unavailable
    @Provides @Singleton fun provideFakeRepositories(): FakeRepositories = FakeRepositories()
    @Provides @Singleton fun provideZoneId(): ZoneId = ZoneId.systemDefault()

    @Provides fun provideParticipantRepository(fakes: FakeRepositories): ParticipantRepository = fakes.participant
    @Provides fun provideSampleRepository(fakes: FakeRepositories): SampleRepository = fakes.samples
    @Provides fun provideLabelRepository(fakes: FakeRepositories): LabelRepository = fakes.labels
    @Provides fun provideDeviceRepository(fakes: FakeRepositories): DeviceRepository = fakes.devices
    @Provides fun provideSyncController(fakes: FakeRepositories): SyncController = fakes.sync
    @Provides fun provideMetricsRepository(fakes: FakeRepositories): MetricsRepository = fakes.metrics
    @Provides fun provideExportController(fakes: FakeRepositories): ExportController = fakes.export
}
