package com.lab.ringcollect.feature.export.upload

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class UploadWorkSchedulerTest {

  private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @Test
    fun uniqueWorkSurvivesReenqueue() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            server.start()
            val prefs = DefaultUploadPreferences(context)
            val scheduler = UploadWorkScheduler(context, prefs)
            val exportId = 42L
            val zip = File(context.filesDir, "exports/$exportId.zip").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(16) { 1 })
            }
            scheduler.enqueue(exportId, zip.absolutePath, "{}")
            scheduler.enqueue(exportId, zip.absolutePath, "{}")
            val infos = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork("${ExportUploadWorker.UNIQUE_PREFIX}$exportId")
                .get()
            assertEquals(1, infos.size)
            assertEquals(WorkInfo.State.ENQUEUED, infos[0].state)
        }
    }
}
