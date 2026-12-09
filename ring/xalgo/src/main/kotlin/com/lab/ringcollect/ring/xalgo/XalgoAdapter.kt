package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.ble.BleException
import com.lab.ringcollect.core.ble.ConnectionState
import com.lab.ringcollect.core.ble.GattClient
import com.lab.ringcollect.core.model.BindResult
import com.lab.ringcollect.core.model.BoundDevice
import com.lab.ringcollect.core.model.Capability
import com.lab.ringcollect.core.model.Credentials
import com.lab.ringcollect.core.model.DeviceInfo
import com.lab.ringcollect.core.model.RingAdapter
import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.RingSession
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.ScanInfo
import com.lab.ringcollect.core.model.SyncError
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import timber.log.Timber

/**
 * 自研 XALGO 戒指适配器（WP3）：门面 + 策略注入。
 *
 * - 绑定/鉴权：`01 01`（首次）、`01 03`（V1.16 每次连接）；`auth_id` 由调用方通过 [Credentials.Xalgo] 传入，本模块不生成、不保存、不打印。
 * - 版本选择：`03 21` → [XalgoProtocolSelector]；V1.16 走 [XalgoSessionV116]，V1.15 走 [XalgoSessionV115]，**不混用**。
 * - 只读取与解码；**确认**（V1.16 `04 06` / V1.15 `status=2`）只会在编排层把批次落库后调用 `RingSession.commit(token)` 时发出。
 * - 不发任何厂测/恢复出厂/关机类命令（`05 01`、`FF 01` 等）。
 */
class XalgoAdapter(private val config: XalgoConfig) : RingAdapter {

    @Inject
    constructor() : this(XalgoConfig())

    override val ringType: RingType = RingType.XALGO

    override val capabilities: Set<Capability> = setOf(
        Capability.HISTORY_SYNC, Capability.REALTIME_STREAM, Capability.STEPS_NATIVE, Capability.RAW_PPG,
    )

    /** 决策 D5 第 6 条：按厂商数据 company id `0x5258`（广播里的 `'X' 'R'`）判断。 */
    override fun matches(scan: ScanInfo): Boolean = scan.manufacturerData.containsKey(XalgoProtocol.COMPANY_ID)

    override suspend fun bind(gatt: GattClient, credentials: Credentials): BindResult {
        val authId = authIdOf(credentials)
        val startedMono = config.monoMs()
        val opened = openLink(gatt, deviceId = 0)
        val link = opened.link
        try {
            val authStart = config.monoMs()
            val reply = try {
                link.request(
                    XalgoProtocol.CMD_BIND, XalgoProtocol.KEY_BIND,
                    LeWriter(17).u8(0x00 /* 安卓 */).bytes(authId).toByteArray(),
                    lenient = true,
                )
            } catch (e: XalgoErrorFrameException) {
                throw e.toRingException()
            }
            val result = if (reply.data.isNotEmpty()) reply.data.u8(0) else 0xFF
            runCatching { android.util.Log.w("RingCollectBind", "RING_BIND_RESULT command=BIND result=$result length=${reply.data.size}") }
            when (result) {
                1 -> {}
                2, 3 -> throw RingException(SyncError.BOUND_BY_OTHER)
                else -> throw RingException(SyncError.PROTOCOL_ERROR)
            }
            val authMs = config.monoMs() - authStart
            val infoStart = config.monoMs()
            val dev = try {
                readDeviceReply(link, lenient = true)
            } catch (e: XalgoErrorFrameException) {
                // 绑定应答不一定同时完成会话鉴权：V1.16 戒指要求先 01 03 才给完整信息
                if (e.code != XalgoProtocol.Err.NOT_AUTHENTICATED) throw e.toRingException()
                applyProtocol(link, RingProtocol.V116)
                authenticate(link, RingProtocol.V116, authId)
                readDeviceReply(link, lenient = false)
            }
            val infoMs = config.monoMs() - infoStart
            val protocol = XalgoProtocolSelector.select(dev)
            applyProtocol(link, protocol)
            Timber.i(
                "XALGO handshake op=bind protocol=%s mtu=%d mtu_ms=%d cccd_ms=%d auth_ms=%d info_ms=%d total_ms=%d",
                protocol.name, opened.mtu, opened.mtuMs, opened.cccdMs, authMs, infoMs, config.monoMs() - startedMono,
            )
            val battery = readBattery(link, lenient = protocol != RingProtocol.V116, legacy23 = dev.deviceType == null)
            val info = buildInfo(gatt.mac, dev, protocol, battery, timeSynced = null, tsMode = null)
            return BindResult(
                device = BoundDevice(
                    deviceId = 0, ringType = RingType.XALGO, mac = gatt.mac, serial = dev.serial,
                    model = XalgoProtocol.MODEL, firmware = dev.softVersion, adNamePrefix = XalgoProtocol.ADV_NAME,
                ),
                info = info,
            )
        } finally {
            link.close()
        }
    }

    override suspend fun openSession(gatt: GattClient, device: BoundDevice, credentials: Credentials): RingSession {
        val authId = authIdOf(credentials)
        val startedMono = config.monoMs()
        val opened = openLink(gatt, device.deviceId)
        val link = opened.link
        try {
            // 1) 读 03 21 选协议（未鉴权时只允许最小版本信息；若戒指要求先鉴权，退回按 V1.16 先 01 03）
            val infoStart = config.monoMs()
            var reply: XalgoDeviceReply? = try {
                readDeviceReply(link, lenient = true)
            } catch (e: XalgoErrorFrameException) {
                if (e.code != XalgoProtocol.Err.NOT_AUTHENTICATED) throw e.toRingException()
                null
            }
            val protocol = reply?.let { XalgoProtocolSelector.select(it) } ?: RingProtocol.V116
            applyProtocol(link, protocol)
            val lenient = protocol != RingProtocol.V116

            // 2) 鉴权：V1.16 每次连接 01 03；V1.15 沿用 01 01（#13）
            val authStart = config.monoMs()
            authenticate(link, protocol, authId)
            val authMs = config.monoMs() - authStart
            if (protocol == RingProtocol.V116) reply = readDeviceReply(link, lenient = false) // 鉴权后才有完整类型清单
            val infoMs = (config.monoMs() - infoStart) - authMs
            val dev = reply!!

            Timber.i(
                "XALGO handshake op=session protocol=%s mtu=%d mtu_ms=%d cccd_ms=%d info_ms=%d auth_ms=%d total_ms=%d",
                protocol.name, opened.mtu, opened.mtuMs, opened.cccdMs, infoMs.coerceAtLeast(0L), authMs, config.monoMs() - startedMono,
            )

            // 3) 电量、对时、监测配置
            val battery = readBattery(link, lenient, legacy23 = dev.deviceType == null)
            val timeSynced = setTime(link, protocol, legacy23 = dev.deviceType == null)
            val monitoringStatus = configureMonitoring(link, protocol, dev.deviceType == null)
            val tsOffset = if (protocol == RingProtocol.V115) detectV115TimestampOffset(link) else 0

            val info = buildInfo(
                gatt.mac, dev, protocol, battery, timeSynced,
                tsMode = if (protocol == RingProtocol.V115) (if (tsOffset == 0) "UTC" else "LOCAL") else "UTC",
                monitoringStatus = monitoringStatus,
            )
            Timber.i("XALGO session opened: protocol=%s fw=%s", protocol, dev.softVersion)
            return when (protocol) {
                RingProtocol.V116 -> XalgoSessionV116(link, device, config, info, dev)
                RingProtocol.V115 -> XalgoSessionV115(link, device, config, info, dev, tsOffset)
            }
        } catch (e: XalgoErrorFrameException) {
            link.close()
            throw e.toRingException()
        } catch (e: Throwable) {
            link.close()
            throw e
        }
    }

    // ------------------------------------------------------------------ 连接与握手

    private class OpenedLink(
        val link: XalgoLink,
        val mtu: Int,
        val mtuMs: Long,
        val cccdMs: Long,
    )

    private fun authIdOf(credentials: Credentials): ByteArray {
        val c = credentials as? Credentials.Xalgo ?: throw IllegalArgumentException("XALGO needs Credentials.Xalgo")
        require(c.authId.size == 16) { "auth_id must be 16 bytes" }
        return c.authId
    }

    private suspend fun openLink(gatt: GattClient, deviceId: Long): OpenedLink {
        if (gatt.connectionState.value != ConnectionState.CONNECTED) gatt.connect()
        val mtuStart = config.monoMs()
        val mtu = try {
            gatt.requestMtu(XalgoProtocol.DEFAULT_MTU)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BleException) {
            // A timed-out or disconnected MTU request has already retired the native GATT.
            // Do not mask that failure by falling back to MTU 23 and failing later on CCCD.
            if (gatt.connectionState.value != ConnectionState.CONNECTED ||
                e.kind == BleException.Kind.TIMEOUT ||
                e.kind == BleException.Kind.DISCONNECTED ||
                e.kind == BleException.Kind.NOTIFY_OVERFLOW
            ) {
                Timber.w("XALGO MTU request fatal kind=%s state=%s", e.kind, gatt.connectionState.value)
                throw e
            }
            Timber.w("XALGO MTU request non-fatal kind=%s; falling back to 23", e.kind)
            23
        } catch (e: Exception) {
            if (gatt.connectionState.value != ConnectionState.CONNECTED) throw e
            Timber.w("XALGO MTU request failed: %s; falling back to 23", e.javaClass.simpleName)
            23
        }
        val mtuMs = config.monoMs() - mtuStart
        val link = XalgoLink(gatt, CoroutineScope(SupervisorJob() + config.workContext), config, deviceId)
        link.maxWrite = (mtu - 3).coerceIn(20, 244)
        link.start() // 先订阅通知流，再写 CCCD，避免丢开头的 Notify
        val cccdStart = config.monoMs()
        try {
            gatt.enableNotify(XalgoProtocol.SERVICE_UUID, XalgoProtocol.NOTIFY_UUID)
        } catch (e: Throwable) {
            link.close()
            throw e
        }
        return OpenedLink(link = link, mtu = mtu, mtuMs = mtuMs, cccdMs = config.monoMs() - cccdStart)
    }

    private fun applyProtocol(link: XalgoLink, protocol: RingProtocol) {
        when (protocol) {
            RingProtocol.V116 -> {
                link.assembler.acceptedHeaders = setOf(XalgoProtocol.HEADER_RING_TO_APP)
                link.assembler.allowBigEndianCrc = false
                link.decoderVersion = XalgoHistoryDecoder.VERSION_V116
            }
            RingProtocol.V115 -> {
                link.assembler.acceptedHeaders = if (XalgoAssumptions.V115_ACCEPT_ANY_HEADER) null else setOf(XalgoProtocol.HEADER_APP_TO_RING, XalgoProtocol.HEADER_RING_TO_APP)
                link.assembler.allowBigEndianCrc = XalgoAssumptions.V115_ACCEPT_BIG_ENDIAN_CRC
                link.decoderVersion = XalgoHistoryDecoder.VERSION_V115
            }
        }
    }

    private suspend fun readDeviceReply(link: XalgoLink, lenient: Boolean): XalgoDeviceReply {
        val f = link.request(XalgoProtocol.CMD_GET, XalgoProtocol.KEY_GET_DEVICE_INFO, lenient = lenient)
        return XalgoProtocolSelector.parse(f.data)
    }

    private suspend fun authenticate(link: XalgoLink, protocol: RingProtocol, authId: ByteArray) {
        val reply = try {
            if (protocol == RingProtocol.V116) {
                link.request(XalgoProtocol.CMD_BIND, XalgoProtocol.KEY_AUTH, authId, lenient = false)
            } else {
                link.request(
                    XalgoProtocol.CMD_BIND, XalgoProtocol.KEY_BIND,
                    LeWriter(17).u8(0x00).bytes(authId).toByteArray(), lenient = true,
                )
            }
        } catch (e: XalgoErrorFrameException) {
            throw e.toRingException()
        }
        val result = if (reply.data.isNotEmpty()) reply.data.u8(0) else 0xFF
        runCatching { android.util.Log.w("RingCollectBind", "RING_BIND_RESULT command=AUTH_${protocol.name} result=$result length=${reply.data.size}") }
        if (protocol == RingProtocol.V116) {
            when (result) {
                0 -> {}
                1 -> throw RingException(SyncError.AUTH_KEY_INVALID)
                2 -> throw RingException(SyncError.RING_FACTORY_STATE)
                else -> throw RingException(SyncError.PROTOCOL_ERROR)
            }
        } else {
            when (result) {
                1 -> {}
                2, 3 -> throw RingException(SyncError.BOUND_BY_OTHER)
                else -> throw RingException(SyncError.PROTOCOL_ERROR)
            }
        }
    }

    private suspend fun readBattery(link: XalgoLink, lenient: Boolean, legacy23: Boolean): XalgoBattery? = try {
        val f = link.request(XalgoProtocol.CMD_GET, XalgoProtocol.KEY_GET_BATTERY, lenient = lenient)
        XalgoBattery.decode(f.data, legacy23)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w("XALGO battery read failed: %s", e.javaClass.simpleName)
        null
    }

    /** `02 01` 对时：exact23 用 UTC 日期字段 + zone 小时；typed24/V1.16 保留原有日期字段与 zone 编码。失败只告警。 */
    private suspend fun setTime(link: XalgoLink, protocol: RingProtocol, legacy23: Boolean): Boolean {
        val data = XalgoTimeCommand.encode(config.nowMs(), config.zoneOffsetSeconds(), protocol, legacy23)
        return try {
            val f = link.request(XalgoProtocol.CMD_SET, XalgoProtocol.KEY_SET_TIME, data, lenient = protocol != RingProtocol.V116)
            (f.data.isNotEmpty() && f.data.u8(0) == 1).also { if (!it) Timber.w("XALGO set time rejected") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w("XALGO set time failed: %s", e.javaClass.simpleName)
            false
        }
    }

    /** 自动监测配置 + HR_1HZ 离线窗口（TLV 由 [XalgoConfig.hr1HzEncoder] 提供，固件未定稿前默认不发）。失败只告警。 */
    private suspend fun configureMonitoring(link: XalgoLink, protocol: RingProtocol, legacy23: Boolean): Map<String, String> {
        val status = linkedMapOf<String, String>()
        val lenient = protocol != RingProtocol.V116
        val settings = if (legacy23 && config.monitoring == XalgoDefaults.MONITORING) XalgoDefaults.LEGACY23_MONITORING else config.monitoring
        for (m in settings) {
            try {
                val ack = link.request(XalgoProtocol.CMD_SET, m.kind.key, m.encode(), lenient = lenient)
                if (legacy23) {
                    status["monitor_${m.kind.name.lowercase(java.util.Locale.ROOT)}"] = Legacy23Monitoring.verify(m, ack.data) {
                        link.request(XalgoProtocol.CMD_GET, m.kind.key, lenient = true).data
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status["monitor_${m.kind.name.lowercase(java.util.Locale.ROOT)}"] = Legacy23Monitoring.failure(e)
                Timber.w("XALGO monitor config %s failed: %s", m.kind, e.javaClass.simpleName)
            }
        }
        if (protocol == RingProtocol.V116) {
            val zoneQ15 = config.zoneOffsetSeconds() / 900
            val cmd = config.hr1HzEncoder.encode(config.hr1HzWindow, zoneQ15)
            if (cmd == null) {
                Timber.w("XALGO HR_1HZ window not configured: firmware TLV pending (window=%s)", config.hr1HzWindow)
            } else {
                try {
                    link.request(cmd.first, cmd.second, cmd.third, lenient = false)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w("XALGO HR_1HZ window config failed: %s", e.javaClass.simpleName)
                }
            }
        }
        return status
    }

    /** V1.15 时间戳 UTC/本地判定（#7）。返回设备时间戳相对 UTC 的偏移秒（UTC=0）。 */
    private suspend fun detectV115TimestampOffset(link: XalgoLink): Int {
        val off = config.zoneOffsetSeconds()
        return when (config.v115TimestampMode) {
            V115TimestampMode.UTC -> 0
            V115TimestampMode.LOCAL -> off
            V115TimestampMode.AUTO -> {
                if (off == 0) return 0
                try {
                    val f = link.request(XalgoProtocol.CMD_GET, XalgoProtocol.KEY_GET_STEPS, lenient = true)
                    if (f.data.size < 4) return 0
                    val diff = f.data.u32(0) - config.nowMs() / 1000
                    if (kotlin.math.abs(diff - off) <= 120) off else 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.w("XALGO V1.15 timestamp probe failed: %s; assuming UTC", e.javaClass.simpleName)
                    0
                }
            }
        }
    }

    private fun buildInfo(
        mac: String, dev: XalgoDeviceReply, protocol: RingProtocol, battery: XalgoBattery?, timeSynced: Boolean?, tsMode: String?,
        monitoringStatus: Map<String, String> = emptyMap(),
    ): DeviceInfo {
        val extra = linkedMapOf("protocol" to protocol.name)
        extra.putAll(monitoringStatus)
        if (dev.deviceType == null) extra["acceleration_status"] = "UNSUPPORTED_PROTOCOL_UNCONFIRMED"
        dev.extension?.let {
            extra["protocol_version"] = "${it.major}.${it.minor}.${it.patch}"
            extra["hardware"] = it.hardwareVersion
            extra["storage_total"] = it.storageTotal.toString()
            extra["storage_used"] = it.storageUsed.toString()
            extra["overflow_count"] = it.overflowCount.toString()
        }
        timeSynced?.let { extra["time_synced"] = it.toString() }
        tsMode?.let { extra["timestamp_mode"] = it }
        if (timeSynced != null) extra["time_command_format"] = if (dev.deviceType == null) "UTC_FIELDS_ZONE_HOURS" else "LOCAL_FIELDS_LEGACY_FORMAT"
        return DeviceInfo(
            serial = dev.serial, model = XalgoProtocol.MODEL, firmware = dev.softVersion, mac = mac,
            batteryPct = battery?.pct, charging = battery?.charging, extra = extra,
        )
    }
}
