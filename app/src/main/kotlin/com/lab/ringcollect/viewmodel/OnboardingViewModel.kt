package com.lab.ringcollect.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.BuildConfig
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.ScannedRing
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Base64
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class OnboardingUiState(
    val consentChecked: Boolean = false,
    val enrollError: String? = null,
    val scannedRings: List<ScannedRing> = emptyList(),
    val bindInProgress: Boolean = false,
    val bound: Boolean = false,
    val demoEnrolled: Boolean = false,
    val enrolling: Boolean = false,
    val localEnrollmentReady: Boolean = false,
    val localEnrollmentOwner: Long? = null,
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val participant: ParticipantRepository,
    private val devices: DeviceRepository,
) : ViewModel() {

    private val mutable = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = mutable.asStateFlow()

    val hasParticipant = participant.participant.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        viewModelScope.launch {
            var previousOwner: Long? = null
            participant.participant.collect { current ->
                if (current?.enrollmentId != previousOwner) {
                    mutable.value = mutable.value.copy(
                        bound = false,
                        localEnrollmentReady = mutable.value.localEnrollmentOwner == current?.enrollmentId && current != null,
                        localEnrollmentOwner = mutable.value.localEnrollmentOwner?.takeIf { it == current?.enrollmentId },
                    )
                    previousOwner = current?.enrollmentId
                }
            }
        }
    }

    fun prepareRingBinding() {
        mutable.value = mutable.value.copy(bound = false, enrollError = null)
    }

    fun setConsent(checked: Boolean) {
        mutable.value = mutable.value.copy(consentChecked = checked)
    }

    /** Called only after the UI rechecks the real Bluetooth grants and radio. */
    fun prepareLocalEnrollment() {
        if (mutable.value.enrolling) return
        mutable.value = mutable.value.copy(enrolling = true, enrollError = null,
            localEnrollmentReady = false, localEnrollmentOwner = null, bound = false)
        viewModelScope.launch {
            try {
                val existing = participant.participant.first()
                if (!mutable.value.consentChecked &&
                    (existing == null || existing.enrollmentId <= 0 || existing.consentAtUtcMs <= 0)) {
                    mutable.value = mutable.value.copy(enrollError = "请先确认知情同意")
                    return@launch
                }
                when (val result = participant.ensureLocalEnrollment()) {
                    is EnrollResult.Success -> {
                        val owner = result.participant.enrollmentId
                        check(owner > 0 && participant.participant.first()?.enrollmentId == owner)
                        mutable.value = mutable.value.copy(localEnrollmentReady = true, localEnrollmentOwner = owner)
                    }
                    is EnrollResult.Failure -> mutable.value = mutable.value.copy(enrollError = "本机采集初始化未完成，请重试")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { mutable.value = mutable.value.copy(enrollError = "本机采集初始化未完成，请重试") }
            finally { mutable.value = mutable.value.copy(enrolling = false) }
        }
    }

    fun simulateQrEnroll() {
        if (!BuildConfig.DEMO_MODE) return
        viewModelScope.launch {
            participant.resetEnrollment()
            val payload = buildDemoQr(showPrediction = false)
            when (val r = participant.enroll(payload)) {
                is EnrollResult.Success -> mutable.value = mutable.value.copy(enrollError = null, demoEnrolled = true)
                is EnrollResult.Failure -> mutable.value = mutable.value.copy(enrollError = com.lab.ringcollect.ui.VisibleErrorMapper.enrollment(r.reason))
            }
        }
    }

    fun skipToDemoMain() {
        if (!BuildConfig.DEMO_MODE) return
        viewModelScope.launch {
            participant.resetEnrollment()
            val payload = buildDemoQr(showPrediction = false)
            participant.enroll(payload)
            devices.bindXalgo("C0:2E:84:32:05:65")
            mutable.value = mutable.value.copy(demoEnrolled = true, bound = true)
        }
    }

    fun scanFeedback(message: String) { mutable.value = mutable.value.copy(enrollError = message) }

    fun enrollQr(payload: String) {
        if (mutable.value.enrolling) return
        mutable.value = mutable.value.copy(enrolling = true, enrollError = null, demoEnrolled = false, bound = false)
        viewModelScope.launch {
            try {
                when (val result = participant.enroll(payload)) {
                    is EnrollResult.Success -> mutable.value = mutable.value.copy(demoEnrolled = true)
                    is EnrollResult.Failure -> mutable.value = mutable.value.copy(enrollError = com.lab.ringcollect.ui.VisibleErrorMapper.enrollment(result.reason))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { mutable.value = mutable.value.copy(enrollError = "扫码未完成，请重试") }
            finally { mutable.value = mutable.value.copy(enrolling = false) }
        }
    }

    private var scanJob: Job? = null

    fun startScan() {
        val previous = scanJob
        previous?.cancel()
        scanJob = viewModelScope.launch {
            previous?.join()
            devices.scanXalgo().collect { list ->
                mutable.value = mutable.value.copy(scannedRings = list)
            }
        }
    }

    fun bindXalgo(mac: String) {
        if (mutable.value.bindInProgress) return
        val owner = hasParticipant.value?.enrollmentId
        // Set synchronously, before launch, so a second tap cannot enqueue another bind.
        mutable.value = mutable.value.copy(bindInProgress = true, bound = false, enrollError = null)
        viewModelScope.launch {
            var stage = "ENROLLMENT_REQUIRED"
            try {
                // Stop low-latency BLE scanning before GATT connect to avoid radio contention.
                val activeScan = scanJob
                scanJob = null
                activeScan?.cancelAndJoin()
                check(owner != null && owner > 0 && participant.participant.first()?.enrollmentId == owner)
                stage = "BIND"
                devices.bindXalgo(mac)
                stage = "OWNER_CHECK"
                check(participant.participant.first()?.enrollmentId == owner)
                mutable.value = mutable.value.copy(bound = true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val errorCode = (failure as? RingException)?.error?.name
                    ?: if (stage == "BIND") "UNCLASSIFIED" else SyncError.OWNER_BOUNDARY_REQUIRED.name
                val type = failure.javaClass.simpleName
                    .replace(Regex("[^A-Za-z0-9_$]"), "_").take(64).ifEmpty { "Throwable" }
                // Fixed codes only, independent of Timber; never log the exception or its cause.
                runCatching { android.util.Log.w("RingCollectBind", "RING_BIND_FAILURE stage=$stage error=$errorCode type=$type") }
                mutable.value = mutable.value.copy(bound = false, enrollError = "绑定失败，请重试")
            } finally {
                mutable.value = mutable.value.copy(bindInProgress = false)
            }
        }
    }

    override fun onCleared() {
        scanJob?.cancel()
        scanJob = null
        super.onCleared()
    }

    private fun buildDemoQr(showPrediction: Boolean): String {
        val json = """
            {"v":2,"participant":"P023","server":"https://ring.lab.internal","upload_token":"demo","show_cycle_prediction":$showPrediction}
        """.trimIndent()
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        return "RINGCOLLECT2:$b64"
    }
}
