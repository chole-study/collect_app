package com.lab.ringcollect.ui001

import java.io.File
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UI001FrozenIntegrityTest {
    @Test fun workerTimezoneExamMatchesApprovedFrozenBytes() {
        val root = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val bytes = File(root, "app/src/test/kotlin/com/lab/ringcollect/ui001/UI001WorkerTimezoneTest.kt").readBytes()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("27ac1d0be4079fa2ccfacb9e02b5101396d8f8885aa0f879ab50558b939e4a18", hash)
    }
}
