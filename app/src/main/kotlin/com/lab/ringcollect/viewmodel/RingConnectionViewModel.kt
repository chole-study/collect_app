package com.lab.ringcollect.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.repo.DeviceRepository
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.ScannedRing
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class RingConnectionUiState(
    val rings: List<ScannedRing> = emptyList(),
    val scanning: Boolean = false,
    val binding: Boolean = false,
    val bound: Boolean = false,
    val message: String? = null,
)

/** Manage a ring under the existing owner; this entry never creates/replaces enrollment or keys. */
@HiltViewModel
class RingConnectionViewModel @Inject constructor(
    private val participant: ParticipantRepository,
    private val devices: DeviceRepository,
) : ViewModel() {
    private val mutable = MutableStateFlow(RingConnectionUiState())
    val state = mutable.asStateFlow()
    private var active = false
    private var generation = 0L
    private var scanJob: Job? = null
    private var bindJob: Job? = null
    private var observedOwner: Long? = null
    private var ownerObserved = false
    private val hardwareLifecycle = Mutex()

    init {
        viewModelScope.launch {
            participant.participant.collect { owner ->
                val current = owner?.enrollmentId
                if (ownerObserved && current != observedOwner) {
                    cancelWork()
                    mutable.value = RingConnectionUiState(message = "采集记录已变化，请返回后重试")
                }
                observedOwner = current
                ownerObserved = true
            }
        }
    }

    fun enter() {
        cancelWork()
        active = true
        mutable.value = RingConnectionUiState()
    }

    fun leave() {
        active = false
        cancelWork()
        mutable.value = RingConnectionUiState()
    }
    fun resume() { active = true }
    fun pause() { active = false; cancelWork() }

    private fun cancelWork() {
        generation++
        scanJob?.cancel(); bindJob?.cancel()
        mutable.value = mutable.value.copy(scanning = false, binding = false)
    }

    fun startScan() {
        if (!active || mutable.value.binding) return
        val oldScan = scanJob
        oldScan?.cancel()
        val token = ++generation
        mutable.value = mutable.value.copy(rings = emptyList(), scanning = true, bound = false, message = null)
        scanJob = viewModelScope.launch {
            try {
                oldScan?.join()
                hardwareLifecycle.withLock {
                    if (!active || token != generation) return@withLock
                    val owner = participant.participant.first()?.enrollmentId
                    check(owner != null && owner > 0)
                    devices.scanXalgo().collect { rings ->
                        if (active && token == generation) mutable.value = mutable.value.copy(rings = rings)
                    }
                    if (active && token == generation && mutable.value.rings.isEmpty()) {
                        mutable.value = mutable.value.copy(message = "未发现戒指，请靠近手机后重新扫描")
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (active && token == generation) mutable.value = mutable.value.copy(message = "扫描未完成，请确认蓝牙权限后重试")
            } finally {
                if (token == generation) mutable.value = mutable.value.copy(scanning = false)
            }
        }
    }

    fun bind(mac: String) {
        if (!active || mutable.value.binding) return
        val expectedOwner = observedOwner
        val token = ++generation
        mutable.value = mutable.value.copy(binding = true, scanning = false, bound = false, message = null)
        bindJob = viewModelScope.launch {
            try {
                scanJob?.cancelAndJoin()
                // Shared with scanning: a cancelled older bind may still be disconnecting in
                // NonCancellable cleanup. Neither a new scan nor a new bind may overlap it.
                hardwareLifecycle.withLock {
                    if (!active || token != generation) return@withLock
                    val owner = participant.participant.first()?.enrollmentId
                    check(owner != null && owner > 0 && owner == expectedOwner)
                    devices.bindXalgo(mac)
                    check(participant.participant.first()?.enrollmentId == owner)
                    if (active && token == generation) mutable.value = mutable.value.copy(bound = true,
                        message = null)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val error = (failure as? RingException)?.error
                val text = when (error) {
                    SyncError.BT_OFF -> "请开启蓝牙后重试"
                    SyncError.PERMISSION_DENIED -> "请允许蓝牙权限后重试"
                    SyncError.BOUND_BY_OTHER -> "戒指已绑定其他设备，请先解除原绑定"
                    SyncError.DEVICE_BUSY -> "戒指正被其他应用占用，请关闭后重试"
                    SyncError.TIMEOUT, SyncError.DEVICE_NOT_FOUND -> "未连接到戒指，请将戒指靠近手机后重试"
                    else -> "连接未完成，请重试"
                }
                if (active && token == generation) mutable.value = mutable.value.copy(message = text)
                runCatching { android.util.Log.w("RingCollectBind", "RING_MANAGE_FAILURE error=${error?.name ?: "UNCLASSIFIED"}") }
            } finally {
                if (token == generation) mutable.value = mutable.value.copy(binding = false)
            }
        }
    }

    override fun onCleared() { leave(); super.onCleared() }
}
