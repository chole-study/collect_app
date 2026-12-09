package com.lab.ringcollect

import com.lab.ringcollect.testing.replay.FakeRepositories
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OuraImportFakeTest {

    @Test
    fun importZipSucceedsWithNormalUri() = runTest {
        val repos = FakeRepositories()
        val events = repos.devices.importOuraZip("content://downloads/demo.zip").toList()
        assertTrue(events.last() is com.lab.ringcollect.core.model.repo.OuraZipImportProgress.Succeeded)
    }

    @Test
    fun importZipFailsWhenUriContainsFail() = runTest {
        val repos = FakeRepositories()
        val events = repos.devices.importOuraZip("content://fail.zip").toList()
        val last = events.last() as com.lab.ringcollect.core.model.repo.OuraZipImportProgress.Failed
        assertTrue(last.message.contains("校验"))
    }
}
