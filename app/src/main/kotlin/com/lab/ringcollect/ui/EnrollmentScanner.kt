package com.lab.ringcollect.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.lab.ringcollect.R

/** In-process scan: credentials never enter an Activity result Intent or saved-state bundle. */
@Composable
fun rememberEnrollmentScanner(onPayload: (String) -> Unit, onFeedback: (String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val payloadCallback by rememberUpdatedState(onPayload)
    val feedback by rememberUpdatedState(onFeedback)
    var visible by remember { mutableStateOf(false) }
    val cancelled = stringResource(R.string.scan_cancelled)
    val failed = stringResource(R.string.scan_failed)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) visible = true else feedback(failed)
    }
    if (visible) {
        Dialog(onDismissRequest = { visible = false; feedback(cancelled) }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
            Surface {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.scan_qr_prompt))
                    val preview = remember(context) {
                        DecoratedBarcodeView(context).apply {
                            barcodeView.decoderFactory = DefaultDecoderFactory(listOf(BarcodeFormat.QR_CODE))
                            setStatusText("")
                            barcodeView.addStateListener(EnrollmentCameraListener {
                                if (visible) { visible = false; feedback(failed) }
                            })
                            decodeSingle(object : BarcodeCallback {
                                override fun barcodeResult(result: BarcodeResult) {
                                    if (!visible) return
                                    visible = false
                                    pause()
                                    payloadCallback(result.text)
                                }
                                override fun possibleResultPoints(points: MutableList<ResultPoint>?) = Unit
                            })
                        }
                    }
                    DisposableEffect(preview, owner) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) preview.resume()
                            if (event == Lifecycle.Event.ON_PAUSE) preview.pause()
                        }
                        owner.lifecycle.addObserver(observer)
                        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) preview.resume()
                        onDispose { owner.lifecycle.removeObserver(observer); preview.pause() }
                    }
                    AndroidView(factory = { preview }, modifier = Modifier.fillMaxWidth().height(280.dp))
                    TextButton(onClick = { visible = false; feedback(cancelled) }) { Text(stringResource(R.string.cancel)) }
                }
            }
        }
    }
    return {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) visible = true
        else try { permission.launch(Manifest.permission.CAMERA) } catch (_: Exception) { feedback(failed) }
    }
}
