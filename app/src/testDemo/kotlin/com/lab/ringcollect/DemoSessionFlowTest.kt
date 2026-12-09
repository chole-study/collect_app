package com.lab.ringcollect

import com.lab.ringcollect.core.model.repo.ExportController
import com.lab.ringcollect.core.model.repo.ExportMode
import com.lab.ringcollect.core.model.repo.ExportProgress
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.repo.SyncController
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingSessionMarker
import com.lab.ringcollect.core.model.session.SessionCompletionSync
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.session.FinishResult
import com.lab.ringcollect.core.session.StartResult
import com.lab.ringcollect.feature.exercise.ExerciseRepository
import com.lab.ringcollect.feature.sleep.SleepRepository
import com.lab.ringcollect.testing.replay.FakeData
import com.lab.ringcollect.testing.replay.FakeExportController
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.FakeSyncController
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real demo Hilt graph and feature repositories; sync/export remain explicitly simulated. */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class, sdk = [33])
class DemoSessionFlowTest {
    @get:Rule val hilt = HiltAndroidRule(this)
    @Inject lateinit var sleep: SleepRepository
    @Inject lateinit var exercise: ExerciseRepository
    @Inject lateinit var sessions: SessionRepository
    @Inject lateinit var marker: RingSessionMarker
    @Inject lateinit var completionSync: SessionCompletionSync
    @Inject lateinit var sync: SyncController
    @Inject lateinit var export: ExportController

    @Test fun sleepAndExerciseStartMarkFinishThenFakeSyncAndExport() = runBlocking {
        hilt.inject()
        assertTrue(marker is FakeRingSessionMarker)
        assertSame(SessionCompletionSync.None, completionSync)
        assertTrue(sync is FakeSyncController)
        assertTrue(export is FakeExportController)
        val fake = marker as FakeRingSessionMarker

        val asleep = sleep.startSleep() as StartResult.Started
        assertEquals(RingMarkState.ACKED, asleep.session.ringMarkStartState)
        delay(10)
        val awake = sleep.wake(asleep.session.id) as FinishResult.Finished
        assertEquals(SessionStatus.ENDED, awake.session.status)
        assertEquals(RingMarkState.ACKED, awake.session.ringMarkEndState)
        assertEquals(awake.session, sessions.get(asleep.session.id))
        assertSame(FinishResult.NotActive, sleep.wake(asleep.session.id))

        val started = exercise.start(1) as StartResult.Started
        delay(10)
        val ended = exercise.end(started.session.id) as FinishResult.Finished
        assertEquals(SessionStatus.ENDED, ended.session.status)
        assertEquals(RingMarkState.ACKED, ended.session.ringMarkStartState)
        assertEquals(RingMarkState.ACKED, ended.session.ringMarkEndState)
        assertEquals(ended.session, sessions.get(started.session.id))
        assertSame(FinishResult.NotActive, exercise.end(started.session.id))
        assertEquals(listOf(asleep.session.ringSessionId, started.session.ringSessionId), fake.starts.map { it.ringSessionId })
        assertEquals(listOf(asleep.session.ringSessionId, started.session.ringSessionId), fake.ends.map { it.ringSessionId })

        // Demo deliberately has no automatic real sync hook; exercise its explicit fake sync API.
        assertTrue(sync.state.value.values.none { it.running })
        withTimeout(10_000) {
            sync.syncNow(FakeData.XALGO_ID)
            sync.state.first { states -> states.values.any { it.running } }
            sync.state.first { states -> states.values.none { it.running } }
        }
        assertTrue(sync.state.value.values.all { it.error == null })
        // Fake progress never confirms firmware history or claims a real archive was created.
        assertEquals(RingMarkState.ACKED, sessions.get(ended.session.id)!!.ringMarkEndState)
        val progress = withTimeout(10_000) { export.export(ExportMode.FULL, upload = false).toList() }
        assertTrue(progress.any { it is ExportProgress.Saved })
        val done = progress.last() as ExportProgress.Done
        assertTrue(export.history().first().any { it.id == done.row.id })
        for (name in listOf("com.lab.ringcollect.core.sync.SyncOrchestrator", "com.lab.ringcollect.core.db.RingCollectDatabase")) {
            assertFalse("real BLE pipeline must stay off demo classpath: $name", runCatching { Class.forName(name) }.isSuccess)
        }
    }
}
