package com.lab.ringcollect.di

import com.lab.ringcollect.core.model.repo.AttachmentRepository
import com.lab.ringcollect.core.model.repo.SessionRepository
import com.lab.ringcollect.core.model.session.ActivityCatalogV1
import com.lab.ringcollect.core.model.session.CollectionSession
import com.lab.ringcollect.core.model.session.RingMarkState
import com.lab.ringcollect.core.model.session.RingProfile
import com.lab.ringcollect.core.model.session.RingSessionMarker
import com.lab.ringcollect.core.model.session.SessionEndReason
import com.lab.ringcollect.core.model.session.SessionKind
import com.lab.ringcollect.core.model.session.SessionSource
import com.lab.ringcollect.core.model.session.SessionStatus
import com.lab.ringcollect.core.model.session.SessionCompletionSync
import com.lab.ringcollect.core.model.session.TimeSource
import com.lab.ringcollect.core.session.SessionPolicy
import com.lab.ringcollect.testing.replay.FakeRingSessionMarker
import com.lab.ringcollect.testing.replay.InMemoryAttachmentRepository
import com.lab.ringcollect.testing.replay.InMemorySessionRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.UUID
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking

/**
 * demo 变体的会话 / 附件 / 戒指标记：内存仓库 + 假戒指 + 合成的三晚睡眠与两次运动（相对"现在"生成）。
 * 不碰 Room，也不会发出任何真实的戒指命令。
 */
@Module
@InstallIn(SingletonComponent::class)
object DemoSessionModule {

    @Provides @Singleton
    fun provideSessionCompletionSync(): SessionCompletionSync = SessionCompletionSync.None

    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    private const val DAY = 24 * HOUR

    @Provides @Singleton
    fun provideSessionRepository(time: TimeSource): SessionRepository {
        val repo = InMemorySessionRepository()
        val tz = time.zone().rules.getOffset(java.time.Instant.ofEpochMilli(time.nowUtcMs())).totalSeconds / 60
        val now = time.nowUtcMs()
        // 今天凌晨 0 点（本地）作为锚点，往前生成合成会话
        val midnight = now - Math.floorMod(now + tz * MIN, DAY)
        runBlocking {
            for (daysAgo in 1..3) {
                val wake = midnight - (daysAgo - 1) * DAY + 7 * HOUR + (daysAgo * 7) * MIN
                val bed = wake - (7 * HOUR + (20 + daysAgo * 9) * MIN)
                repo.insertFinished(sleep(bed, wake, tz))
            }
            val walk = ActivityCatalogV1.selectable().first().activityTypeId
            val run = ActivityCatalogV1.selectable().drop(1).first().activityTypeId
            val ex1 = midnight - DAY + 18 * HOUR
            repo.insertFinished(exercise(walk, ex1, ex1 + 42 * MIN, tz, rpe = 3))
            val ex2 = midnight - 2 * DAY + 7 * HOUR + 30 * MIN
            repo.insertFinished(exercise(run, ex2, ex2 + 31 * MIN, tz, rpe = 6))
        }
        return repo
    }

    @Provides @Singleton
    fun provideAttachmentRepository(): AttachmentRepository = InMemoryAttachmentRepository()

    @Provides @Singleton
    fun provideRingSessionMarker(): RingSessionMarker = FakeRingSessionMarker()

    private fun sleep(bed: Long, wake: Long, tz: Int) = CollectionSession(
        sessionUuid = UUID.randomUUID().toString(),
        ringSessionId = 0,
        kind = SessionKind.SLEEP,
        startUtcMs = bed,
        endUtcMs = wake,
        startTzOffsetMin = tz,
        endTzOffsetMin = tz,
        nightLocalDate = SessionPolicy.nightLocalDate(wake, tz),
        sourceStart = SessionSource.USER,
        sourceEnd = SessionSource.USER,
        status = SessionStatus.ENDED,
        endReason = SessionEndReason.USER,
        ringProfile = RingProfile.NIGHT_V1,
        ringMarkStartState = RingMarkState.CONFIRMED,
        ringMarkEndState = RingMarkState.CONFIRMED,
        maxDurationMin = SessionPolicy.SLEEP_MAX_MIN,
        createdUtcMs = bed,
        updatedUtcMs = wake,
    )

    private fun exercise(typeId: Int, start: Long, end: Long, tz: Int, rpe: Int) = CollectionSession(
        sessionUuid = UUID.randomUUID().toString(),
        ringSessionId = 0,
        kind = SessionKind.EXERCISE,
        activityTypeId = typeId,
        catalogVersion = ActivityCatalogV1.VERSION,
        startUtcMs = start,
        endUtcMs = end,
        startTzOffsetMin = tz,
        endTzOffsetMin = tz,
        sourceStart = SessionSource.USER,
        sourceEnd = SessionSource.USER,
        status = SessionStatus.ENDED,
        endReason = SessionEndReason.USER,
        ringProfile = RingProfile.EXERCISE_V1,
        ringMarkStartState = RingMarkState.CONFIRMED,
        ringMarkEndState = RingMarkState.CONFIRMED,
        maxDurationMin = 180,
        rpeScale = "CR10",
        rpe = rpe,
        createdUtcMs = start,
        updatedUtcMs = end,
    )
}
