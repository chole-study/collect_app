package com.lab.ringcollect

import com.lab.ringcollect.core.model.PrivacyAuditLog
import java.nio.file.Files
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class FilePrivacyAuditLogTest {
    @Test fun persistsOnlyFixedEventAndCountsForResearcher() {
        val root = Files.createTempDirectory("privacy-audit-test").toFile()
        try {
            FilePrivacyAuditLog(root).record(PrivacyAuditLog.Event.ATTACHMENT_PURGE, 3, 1)
            val lines = root.listFiles()!!.single().readLines()
            assertEquals(listOf("ATTACHMENT_PURGE attempted=3 failed=1"), lines)
        } finally { root.deleteRecursively() }
    }
}
