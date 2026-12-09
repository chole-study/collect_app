package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.testing.replay.FakeDeviceRepository
import com.lab.ringcollect.testing.replay.FakeExportController
import com.lab.ringcollect.testing.replay.FakeParticipantRepository
import com.lab.ringcollect.testing.replay.FakeSyncController
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import javax.inject.Inject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D10 #7：demo 变体的依赖图必须全是 Fake。入组、设备、同步、导出都不得落到真实实现——
 * 尤其不能走到真实的 `bindXalgo`（它会去连蓝牙）。这里用真实的 Hilt 图验证，并确认真实实现的类根本不在 demo 的类路径上。
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [33])
class DemoGraphIsFakeTest {
    @get:Rule val hilt = HiltAndroidRule(this)

    @Inject lateinit var participant: ParticipantRepository
    @Inject lateinit var devices: DeviceRepository
    @Inject lateinit var sync: SyncController
    @Inject lateinit var export: ExportController

    @Test
    fun everyRepositoryInDemoIsAFake() {
        hilt.inject()
        assertTrue(participant is FakeParticipantRepository)
        assertTrue(devices is FakeDeviceRepository)
        assertTrue(sync is FakeSyncController)
        assertTrue(export is FakeExportController)
    }

    @Test
    fun realImplementationsAreNotOnDemoClasspath() {
        for (name in listOf(
            "com.lab.ringcollect.core.sync.SyncBootstrap",
            "com.lab.ringcollect.core.db.RingCollectDatabase",
            "com.lab.ringcollect.feature.export.RoomExportController",
        )) {
            assertFalse("$name 不应出现在 demo 变体里", runCatching { Class.forName(name) }.isSuccess)
        }
    }
}
