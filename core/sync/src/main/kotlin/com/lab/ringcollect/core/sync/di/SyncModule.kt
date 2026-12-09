package com.lab.ringcollect.core.sync.di

import android.content.Context
import com.lab.ringcollect.core.ble.AndroidGattClientFactory
import com.lab.ringcollect.core.ble.GattClientFactory
import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.core.model.RingAdapter
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.PreExportSync
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.core.sync.AndroidBleScanner
import com.lab.ringcollect.core.sync.AndroidBluetoothPreflight
import com.lab.ringcollect.core.sync.AndroidXalgoCredentialStore
import com.lab.ringcollect.core.sync.BleScanner
import com.lab.ringcollect.core.sync.BleScannerPrescan
import com.lab.ringcollect.core.sync.RingPrescan
import com.lab.ringcollect.core.sync.BluetoothPreflight
import com.lab.ringcollect.core.sync.DefaultDeviceRepository
import com.lab.ringcollect.core.sync.DefaultSyncController
import com.lab.ringcollect.core.sync.FileResearcherLog
import com.lab.ringcollect.core.sync.ResearcherLog
import com.lab.ringcollect.core.sync.ResearcherXalgoDiagnostics
import com.lab.ringcollect.core.sync.RoomCaptureFileIndex
import com.lab.ringcollect.core.sync.RoomOuraDeviceResolver
import com.lab.ringcollect.core.sync.SyncOrchestrator
import com.lab.ringcollect.core.sync.XalgoCredentialStore
import com.lab.ringcollect.ring.xalgo.XalgoAdapter
import com.lab.ringcollect.ring.xalgo.XalgoConfig
import com.lab.ringcollect.source.ouracapture.saf.OuraDeviceResolver
import com.lab.ringcollect.source.ouracapture.store.CaptureFileIndex
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import javax.inject.Singleton

/**
 * WP4 接线：谁实现哪个接口。
 *
 * | 接口 | 实现 |
 * |---|---|
 * | `DeviceRepository` | [DefaultDeviceRepository] |
 * | `SyncController` | [DefaultSyncController] |
 * | `PreExportSync`（WP5 导出前同步） | [SyncOrchestrator] |
 * | `CaptureFileIndex`（WP1） | [RoomCaptureFileIndex] |
 * | `OuraDeviceResolver`（WP1） | [RoomOuraDeviceResolver] |
 * | `RingAdapter` | `XalgoAdapter`（注入统一的 ZoneId、研究员日志诊断出口） |
 * | `GattClientFactory` | `AndroidGattClientFactory` |
 * | `Set<CaptureParser>`（WP2） | 空集合，WP2 在自己的模块里 `@IntoSet` 追加 |
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SyncBindingsModule {
    @Binds @Singleton abstract fun deviceRepository(impl: DefaultDeviceRepository): DeviceRepository
    @Binds @Singleton abstract fun syncController(impl: DefaultSyncController): SyncController
    @Binds @Singleton abstract fun preExportSync(impl: SyncOrchestrator): PreExportSync
    @Binds @Singleton abstract fun researcherLog(impl: FileResearcherLog): ResearcherLog
    @Binds @Singleton abstract fun credentialStore(impl: AndroidXalgoCredentialStore): XalgoCredentialStore
    @Binds @Singleton abstract fun preflight(impl: AndroidBluetoothPreflight): BluetoothPreflight
    @Binds @Singleton abstract fun scanner(impl: AndroidBleScanner): BleScanner
    @Binds @Singleton abstract fun prescan(impl: BleScannerPrescan): RingPrescan
    @Binds @Singleton abstract fun captureFileIndex(impl: RoomCaptureFileIndex): CaptureFileIndex
    @Binds @Singleton abstract fun ouraDeviceResolver(impl: RoomOuraDeviceResolver): OuraDeviceResolver

    /** WP2 的解析器尚未并入时为空集合；并入后用 `@Binds @IntoSet` 追加即可，编排层无需改动。 */
    @Multibinds abstract fun captureParsers(): Set<CaptureParser>
}

@Module
@InstallIn(SingletonComponent::class)
object SyncProvidersModule {
    @Provides @Singleton
    fun gattClientFactory(@ApplicationContext context: Context): GattClientFactory = AndroidGattClientFactory(context)

    @Provides @Singleton
    fun clock(): Clock = Clock.systemUTC()

    /**
     * D9 #1「统一 ZoneId 注入」：适配器的对时/时间戳判断与 DB、指标、导出共用同一个 `ZoneId` 绑定（`DbModule`），
     * 偏移每次调用时按"当前时刻"计算，夏令时/跨时区后也正确。
     */
    @Provides @Singleton
    fun ringAdapter(zone: ZoneId, log: ResearcherLog): RingAdapter = XalgoAdapter(
        XalgoConfig(
            zoneOffsetSeconds = { zone.rules.getOffset(Instant.now()).totalSeconds },
            diagnostics = ResearcherXalgoDiagnostics(log),
            v115TodayOnly = true,
        ),
    )
}
