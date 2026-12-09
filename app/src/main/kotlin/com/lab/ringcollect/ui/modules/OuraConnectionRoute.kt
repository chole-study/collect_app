package com.lab.ringcollect.ui.modules

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lab.ringcollect.core.ble.AndroidGattClient
import com.lab.ringcollect.core.ble.GattTimeouts
import com.lab.ringcollect.core.model.repo.ReferencePairing
import com.lab.ringcollect.oura.*
import com.lab.ringcollect.ui.VisibleErrorMapper
import com.lab.ringcollect.ui.onboarding.rememberOnboardingPermissionContinue
import java.security.SecureRandom
import kotlinx.coroutines.*

@Composable
internal fun OuraConnectionRoute(onBack: () -> Unit, onConnected: (String?) -> Unit, access: ReferenceAccessViewModel = hiltViewModel()) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val participant by access.participants.participant.collectAsState(initial = null)
    val owner = participant?.takeIf { it.consentAtUtcMs > 0 }?.enrollmentId
    val rings = remember(owner) { mutableStateListOf<NearbyOura>() }
    var selected by remember(owner) { mutableStateOf<NearbyOura?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showAssociation by remember(owner) { mutableStateOf(false) }
    var status by remember(owner) { mutableStateOf("请让戒指靠近手机，然后扫描。") }
    DisposableEffect(lifecycle, owner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) { job?.cancel(); showAssociation = false } }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); job?.cancel() }
    }
    fun runAction(action: suspend (Long) -> Unit) {
        val id = owner ?: return
        if (busy) return
        busy = true
        job = scope.launch {
            try { access.requireOwner(id); action(id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { status = VisibleErrorMapper.operation(error) }
            finally { busy = false }
        }
    }
    suspend fun connected(ring: NearbyOura, id: Long, action: suspend (AndroidGattClient) -> Unit) {
        access.requireOwner(id)
        if (!ring.paired) pairWithAndroid(context, ring.device)
        access.requireOwner(id)
        val client = AndroidGattClient(context, ring.address, GattTimeouts(serviceDiscoveryMs = 12_000, connectRetries = 0), scannedDevice = ring.device)
        try {
            client.connect(22_000)
            check(client.hasGattCharacteristic(OuraService, OuraCommand) && client.hasGattCharacteristic(OuraService, OuraNotify))
            access.requireOwner(id)
            action(client)
        } finally { withContext(NonCancellable) { runCatching { client.disconnect() } } }
    }
    val scan = rememberOnboardingPermissionContinue {
        runAction { id ->
            rings.clear(); selected = null
            rings.addAll(pairedOura(context))
            status = "正在扫描参考戒指…"
            withTimeoutOrNull(12_000) {
                scanOura(context).collect { ring ->
                    access.requireOwner(id)
                    val at = rings.indexOfFirst { ring.matches(it) }
                    if (at < 0) rings.add(ring) else if (!rings[at].paired) rings[at] = ring
                }
            }
            status = if (rings.isEmpty()) "未找到参考戒指，请靠近后重试。" else "请选择参考戒指。"
        }
    }
    val verify = rememberOnboardingPermissionContinue {
        val ring = selected
        if (ring != null) runAction { id ->
            val keys = OuraPairingKeys(access.pairings, id)
            val identity = ring.identity?.let(OuraPairingKeys::identitySlot)
            val pair = identity?.let { keys.load(it) } ?: keys.load(ring.address)
            if (pair == null || pair.startCursor == null) {
                pair?.clear(); showAssociation = true
                status = "请确认将所选戒指关联到当前入组。"
            } else try {
                connected(ring, id) { authenticateReferenceRing(it, pair.key.copyOf()) }
                access.requireOwner(id)
                onConnected(null)
            } finally { pair.clear() }
        }
    }
    fun associate(factory: Boolean) {
        val ring = selected ?: return
        showAssociation = false
        runAction { id ->
            val keys = OuraPairingKeys(access.pairings, id)
            val slots = listOfNotNull(ring.identity?.let(OuraPairingKeys::identitySlot), ring.address).distinct()
            val slot = slots.first()
            status = "正在关联参考戒指…"
            connected(ring, id) { client ->
                if (factory) {
                    val previous = keys.load(slot)
                    val key = ByteArray(16).also(SecureRandom()::nextBytes)
                    try {
                        authenticateReferenceRing(client, key.copyOf(), firstBinding = true,
                            beforeWrite = { access.requireOwner(id); keys.save(slot, ReferencePairing(key, null)) },
                            rejected = { if (previous == null) keys.remove(slot) else keys.save(slot, previous) },
                            accepted = { access.requireOwner(id); keys.save(slot, ReferencePairing(key, 0L)) },
                        )
                    } finally { previous?.clear(); key.fill(0) }
                } else {
                    // This is the only explicit legacy-key entry; ordinary verification never uses it.
                    val currentPair = slots.firstNotNullOfOrNull { keys.load(it) }
                    val key = currentPair?.key?.copyOf()
                        ?: access.pairings.legacyForAssociation(id, slots)
                        ?: error("本机没有可关联的配对信息，请联系研究人员")
                    currentPair?.clear()
                    try {
                        val start = withTimeout(75_000) { referenceAssociationCursor(client, key.copyOf()) }
                        access.requireOwner(id)
                        keys.save(slot, ReferencePairing(key, start))
                    } finally { key.fill(0) }
                }
                access.pairings.clearLegacyAssociation(id, slots)
                access.requireOwner(id)
                onConnected(null)
            }
        }
    }
    SubPageFrame("连接参考戒指", onBack) {
        Text(status)
        rings.forEach { ring ->
            OutlinedButton(onClick = { selected = ring }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text((if (selected?.matches(ring) == true) "已选择 · " else "") + ring.displayName)
            }
        }
        Button(onClick = { if (busy) job?.cancel() else scan() }, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "停止" else "扫描参考戒指") }
        Button(onClick = verify, enabled = selected != null && !busy, modifier = Modifier.fillMaxWidth()) { Text("验证当前入组关联") }
        TextButton(onClick = { showAssociation = true }, enabled = selected != null && !busy) { Text("重新关联所选戒指") }
    }
    if (showAssociation) AlertDialog(
        onDismissRequest = { showAssociation = false },
        title = { Text("关联当前入组") },
        text = { Text("已有配对将从本次关联后的设备记录开始读取，之前的历史数据不会进入本次导出。工厂态绑定仅用于已确认未绑定或已恢复出厂的戒指。") },
        confirmButton = { Column {
            TextButton(onClick = { associate(false) }) { Text("确认关联已有配对") }
            TextButton(onClick = { associate(true) }) { Text("确认工厂态并首次绑定") }
        } },
        dismissButton = { TextButton(onClick = { showAssociation = false }) { Text("取消") } },
    )
}
