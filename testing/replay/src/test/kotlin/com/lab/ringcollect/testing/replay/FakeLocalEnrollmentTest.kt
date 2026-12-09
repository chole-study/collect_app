package com.lab.ringcollect.testing.replay

import com.lab.ringcollect.core.model.repo.EnrollResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FakeLocalEnrollmentTest {
    @Test fun localEntryReusesFakeOwnerAndCreatesLocalOwnerAfterResetWithoutQr() = runTest {
        val repo = FakeParticipantRepository(FakeData())
        val original = repo.participant.first()!!
        assertEquals(original, (repo.ensureLocalEnrollment() as EnrollResult.Success).participant)
        repo.reset()
        val local = (repo.ensureLocalEnrollment() as EnrollResult.Success).participant
        assertNull(local.serverUrl)
        assertEquals("LOCAL-DEMO", local.code)
        assertEquals(local, (repo.ensureLocalEnrollment() as EnrollResult.Success).participant)
        assertEquals(local, repo.participant.first())
    }
}
