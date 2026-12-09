package com.lab.ringcollect.ui

import com.journeyapps.barcodescanner.CameraPreview

/** Only an unavailable signal crosses into UI; camera exception text is never displayed. */
internal class EnrollmentCameraListener(private val onUnavailable: () -> Unit) : CameraPreview.StateListener {
    override fun previewSized() = Unit
    override fun previewStarted() = Unit
    override fun previewStopped() = Unit
    override fun cameraClosed() = Unit
    override fun cameraError(error: Exception) = onUnavailable()
}
