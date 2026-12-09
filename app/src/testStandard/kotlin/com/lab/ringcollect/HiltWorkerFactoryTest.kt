package com.lab.ringcollect

import android.content.Context
import androidx.hilt.work.HiltWorkerFactory
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import com.lab.ringcollect.feature.export.upload.ExportUploadWorker
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import javax.inject.Inject
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * D10 #6：WorkManager 必须使用 [HiltWorkerFactory]，否则带注入依赖的 `ExportUploadWorker`（没有 `(Context, WorkerParameters)`
 * 构造器）无法构建，上传会静默不工作。这里用真实的 Hilt 依赖图证明：
 * 1. 默认工厂构建不出来（反例，说明这个测试确实在检验问题）；
 * 2. `HiltWorkerFactory` 能构建；
 * 3. `RingCollectApp.workManagerConfiguration` 使用的就是它。
 */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [33])
class HiltWorkerFactoryTest {

    @get:Rule val hilt = HiltAndroidRule(this)

    @Inject lateinit var hiltWorkerFactory: HiltWorkerFactory

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun defaultFactory_cannotBuildInjectedWorker() {
        hilt.inject()
        assertThrows(Exception::class.java) {
            TestListenableWorkerBuilder<ExportUploadWorker>(context).build()
        }
    }

    @Test
    fun hiltWorkerFactory_buildsExportUploadWorker() {
        hilt.inject()
        val worker = TestListenableWorkerBuilder<ExportUploadWorker>(context)
            .setWorkerFactory(hiltWorkerFactory)
            .build()
        assertTrue(worker is ExportUploadWorker)
    }

    @Test
    fun application_registersHiltWorkerFactoryWithWorkManager() {
        hilt.inject()
        val app = RingCollectApp()
        app.workerFactory = hiltWorkerFactory
        assertSame(hiltWorkerFactory, app.workManagerConfiguration.workerFactory)
    }
}
