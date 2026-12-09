package com.lab.ringcollect

import com.lab.ringcollect.ui.EnrollmentCameraListener
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EnrollmentCameraListenerTest {
    @Test fun cameraOpenFailureClosesPreviewAndUsesSafeRetryFeedback() {
        var visible = true
        var message: String? = null
        val listener = EnrollmentCameraListener { visible = false; message = "无法打开相机，请检查相机权限后重试" }
        listener.cameraError(IllegalStateException("synthetic sensitive diagnostic"))
        assertFalse(visible)
        assertEquals("无法打开相机，请检查相机权限后重试", message)
        assertFalse(message!!.contains("sensitive"))
    }
    @Test fun normalCameraLifecycleDoesNotReportFailure() {
        var failures = 0
        val listener = EnrollmentCameraListener { failures++ }
        listener.previewSized(); listener.previewStarted(); listener.previewStopped(); listener.cameraClosed()
        assertEquals(0, failures)
    }
}
