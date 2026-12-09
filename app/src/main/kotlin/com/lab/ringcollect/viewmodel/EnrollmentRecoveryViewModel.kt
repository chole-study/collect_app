package com.lab.ringcollect.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.EnrollFailure
import com.lab.ringcollect.core.model.repo.EndEnrollmentResult
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

data class EnrollmentRecoveryState(val busy: Boolean = false, val message: String? = null, val confirmSwitch: Boolean = false)

@HiltViewModel
class EnrollmentRecoveryViewModel @Inject constructor(private val participant: ParticipantRepository) : ViewModel() {
    private val mutable = MutableStateFlow(EnrollmentRecoveryState())
    val state = mutable.asStateFlow()
    fun submit(qr: String) {
        if (mutable.value.busy) return
        mutable.value = EnrollmentRecoveryState(busy = true)
        viewModelScope.launch {
            try {
                mutable.value = when (val result = participant.enroll(qr)) {
                    is EnrollResult.Success -> EnrollmentRecoveryState(message = "扫码成功，当前入组和已采集数据已保留")
                    is EnrollResult.Failure -> if (result.reason == EnrollFailure.ALREADY_ENROLLED)
                        EnrollmentRecoveryState(confirmSwitch = true)
                    else EnrollmentRecoveryState(message = com.lab.ringcollect.ui.VisibleErrorMapper.enrollment(result.reason))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutable.value = EnrollmentRecoveryState(message = "扫码未完成，请重试") }
            finally { mutable.value = mutable.value.copy(busy = false) }
        }
    }

    fun confirmEnd() {
        if (mutable.value.busy || !mutable.value.confirmSwitch) return
        mutable.value = EnrollmentRecoveryState(busy = true)
        viewModelScope.launch {
            try {
                mutable.value = when (participant.endEnrollment(skipExportCheck = false)) {
                    is EndEnrollmentResult.ExportRequired -> EnrollmentRecoveryState(message = "当前入组仍有数据未导出，请先完成加密导出。缺少密钥时请扫描当前入组的二维码补录。")
                    EndEnrollmentResult.Ended, EndEnrollmentResult.NotEnrolled -> EnrollmentRecoveryState(message = "当前入组已结束，已采集数据保留。请重新扫描新入组二维码。")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutable.value = EnrollmentRecoveryState(message = "结束入组未完成，请重试") }
            finally { mutable.value = mutable.value.copy(busy = false) }
        }
    }

    fun dismiss() { if (!mutable.value.busy) mutable.value = EnrollmentRecoveryState() }
}
