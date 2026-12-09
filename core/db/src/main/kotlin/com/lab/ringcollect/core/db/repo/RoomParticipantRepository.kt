package com.lab.ringcollect.core.db.repo

import androidx.room.withTransaction
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.snapshot
import com.lab.ringcollect.core.db.entity.ParticipantHistoryEntity
import com.lab.ringcollect.core.model.repo.EndEnrollmentResult
import com.lab.ringcollect.core.db.security.ResearchKeyStore
import com.lab.ringcollect.core.db.security.UploadTokenStore
import com.lab.ringcollect.core.db.toEntity
import com.lab.ringcollect.core.db.toModel
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.repo.EnrollFailure
import com.lab.ringcollect.core.model.repo.ConsentNotice
import com.lab.ringcollect.core.model.repo.EnrollResult
import com.lab.ringcollect.core.model.repo.Participant
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import java.util.Base64
import java.security.SecureRandom
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

@Singleton
class RoomParticipantRepository @Inject constructor(
    private val db: RingCollectDatabase,
    private val uploadTokenStore: UploadTokenStore,
    private val researchKeyStore: ResearchKeyStore,
    private val referencePairings: com.lab.ringcollect.core.model.repo.ReferencePairingStore = com.lab.ringcollect.core.model.repo.ReferencePairingStore.Unavailable,
) : ParticipantRepository {

    private val enrollmentMutex = Mutex()

    override suspend fun researchKeyForBackup(expectedEnrollmentId: Long): ByteArray? = enrollmentMutex.withLock {
        val current = db.participantDao().get()
        if (expectedEnrollmentId <= 0 || current?.enrollmentId != expectedEnrollmentId || current.consentAtUtcMs <= 0) return@withLock null
        val bytes = researchKeyStore.getKeyBytes(expectedEnrollmentId) ?: return@withLock null
        val after = db.participantDao().get()
        if (bytes.size != ResearchKeyStore.AES_KEY_BYTES || after?.enrollmentId != expectedEnrollmentId || after.consentAtUtcMs <= 0) {
            bytes.fill(0); null
        } else bytes
    }

    override val participant: Flow<Participant?> =
        db.participantDao().observe().map { it?.toModel() }

    override suspend fun ensureLocalEnrollment(): EnrollResult = ensureLocalOwner(recordConsent = true)

    override suspend fun ensureLocalWorkspace(): EnrollResult = ensureLocalOwner(recordConsent = false)

    override suspend fun acceptConsent(expectedEnrollmentId: Long?): EnrollResult =
        ensureLocalOwner(recordConsent = true, checkExpected = true, expectedEnrollmentId = expectedEnrollmentId)

    private suspend fun ensureLocalOwner(recordConsent: Boolean, checkExpected: Boolean = false, expectedEnrollmentId: Long? = null): EnrollResult = try {
        enrollmentMutex.withLock {
            db.withTransaction {
                val existing = db.participantDao().get()
                check(!checkExpected || existing?.enrollmentId == expectedEnrollmentId)
                existing?.let { old ->
                    // An explicit click upgrades a pending owner; startup never takes this branch.
                    val current = if (recordConsent && old.consentAtUtcMs == 0L) {
                        val at = System.currentTimeMillis()
                        check(at > 0)
                        check(db.participantDao().recordConsent(old.enrollmentId, at, ConsentNotice.VERSION) == 1)
                        old.copy(consentAtUtcMs = at, consentVersion = ConsentNotice.VERSION)
                    } else old
                    return@withTransaction EnrollResult.Success(
                        participant = current.toModel(), showCyclePrediction = current.showCyclePrediction,
                    )
                }
                val previousId = db.participantHistoryDao().maxEnrollmentId() ?: 0L
                check(previousId < Long.MAX_VALUE)
                val enrollmentId = previousId + 1
                val key = ByteArray(ResearchKeyStore.AES_KEY_BYTES)
                try {
                    SecureRandom().nextBytes(key)
                    val now = System.currentTimeMillis()
                    val local = Participant(
                        code = "LOCAL-${UUID.randomUUID()}",
                        consentAtUtcMs = if (recordConsent) now else 0L, enrolledAtUtcMs = now,
                        serverUrl = null, enrollmentId = enrollmentId,
                        consentVersion = if (recordConsent) ConsentNotice.VERSION else "",
                    )
                    // No synthetic server/token and no device stubs. Publish only after the
                    // enrollment's export key is durably saved by the Keystore-backed store.
                    researchKeyStore.saveKeyBase64Url(
                        enrollmentId, Base64.getUrlEncoder().withoutPadding().encodeToString(key),
                    )
                    db.participantDao().insert(local.toEntity())
                    EnrollResult.Success(participant = local)
                } finally {
                    key.fill(0)
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "本机采集初始化未完成，请重试")
    }

    override suspend fun enroll(qrPayload: String): EnrollResult {
        if (!qrPayload.startsWith(QR_PREFIX)) {
            return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码格式不对")
        }
        val obj: JsonObject = try {
            val bytes = Base64.getUrlDecoder().decode(qrPayload.removePrefix(QR_PREFIX).trim())
            Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject
                ?: return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码内容无法解析")
        } catch (_: Exception) {
            return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码内容无法解析")
        }
        // Validate every consumed field before consulting or changing the current enrollment.
        fun JsonObject.stringField(name: String): String? {
            val value = this[name] ?: return null
            val primitive = value as? JsonPrimitive ?: throw IllegalArgumentException()
            require(primitive.isString)
            return primitive.content
        }
        fun deviceField(name: String): JsonObject? {
            val value = obj[name] ?: return null
            return value as? JsonObject ?: throw IllegalArgumentException()
        }
        val version: Int?
        val code: String?
        val server: String?
        val token: String?
        val researchKey: String?
        val showPrediction: Boolean
        val ouraSerial: String?
        val ouraCode: String?
        val xalgoMac: String?
        val xalgoCode: String?
        try {
            val v = obj["v"] as? JsonPrimitive
            require(obj["v"] == null || (v != null && !v.isString && v.intOrNull != null))
            version = v?.intOrNull
            code = obj.stringField("participant")
            server = obj.stringField("server")
            token = obj.stringField("upload_token")
            researchKey = obj.stringField("research_key")
            showPrediction = obj["show_cycle_prediction"]?.let {
                val primitive = it as? JsonPrimitive ?: throw IllegalArgumentException()
                require(!primitive.isString)
                primitive.booleanOrNull ?: throw IllegalArgumentException()
            } ?: false
            val oura = deviceField("oura")
            val xalgo = deviceField("xalgo")
            ouraSerial = oura?.stringField("serial")
            ouraCode = oura?.stringField("device_code")
            xalgoMac = xalgo?.stringField("mac")
            xalgoCode = xalgo?.stringField("device_code")
        } catch (_: Exception) {
            return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码格式不对")
        }
        if (version != 2) {
            return EnrollResult.Failure(EnrollFailure.UNSUPPORTED_VERSION, "二维码版本不支持，请联系研究员")
        }
        if (code.isNullOrBlank() || server.isNullOrBlank() || token.isNullOrBlank() || researchKey.isNullOrBlank()) {
            return EnrollResult.Failure(EnrollFailure.MISSING_FIELD, "二维码缺少必要信息")
        }
        val keyBytes = try {
            val decoded = Base64.getUrlDecoder().decode(researchKey.trim())
            if (decoded.size != ResearchKeyStore.AES_KEY_BYTES) {
                decoded.fill(0)
                null
            } else decoded
        } catch (_: Exception) {
            null
        }
        if (keyBytes == null) {
            return EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "研究密钥格式无效")
        }
        return try {
            enrollmentMutex.withLock {
                db.withTransaction {
                    val current = db.participantDao().get()
                    if (current != null) {
                        if (current.code != code) {
                            return@withTransaction EnrollResult.Failure(EnrollFailure.ALREADY_ENROLLED, "这台手机已经入组")
                        }
                        if (current.serverUrl != server) {
                            return@withTransaction EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码与原入组信息不一致，请联系研究人员")
                        }
                        val existingKey = researchKeyStore.getKeyBytes(current.enrollmentId)
                        try {
                            if (existingKey != null && !existingKey.contentEquals(keyBytes)) {
                                return@withTransaction EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "二维码与原入组信息不一致，请联系研究人员")
                            }
                            // A failed commit may have changed the preferences' memory cache.
                            // Persist equal credentials again so a retry cannot mistake it for disk state.
                            researchKeyStore.saveKeyBase64Url(current.enrollmentId, researchKey.trim())
                            uploadTokenStore.saveToken(current.enrollmentId, token)
                        } finally {
                            existingKey?.fill(0)
                        }
                        // Recovery must not publish QR device hints or change consent/settings.
                        return@withTransaction EnrollResult.Success(
                            participant = current.toModel(), showCyclePrediction = current.showCyclePrediction,
                        )
                    }
                    val now = System.currentTimeMillis()
                    val enrollmentId = (db.participantHistoryDao().maxEnrollmentId() ?: 0L) + 1
                    val p = Participant(code = code, consentAtUtcMs = now, serverUrl = server,
                        enrolledAtUtcMs = now, showCyclePrediction = showPrediction, enrollmentId = enrollmentId, consentVersion = ConsentNotice.VERSION)
                    // Credentials must be durably saved before Room can publish a participant.
                    researchKeyStore.saveKeyBase64Url(enrollmentId, researchKey.trim())
                    uploadTokenStore.saveToken(enrollmentId, token)
                    db.participantDao().insert(p.toEntity())
                    if (ouraSerial != null && ouraCode != null) ensureDeviceStub(RingType.OURA, ouraSerial, ouraCode)
                    if (xalgoMac != null && xalgoCode != null) ensureDeviceStub(RingType.XALGO, xalgoMac, xalgoCode)
                    for (device in db.deviceDao().getBound()) db.enrollmentDeviceDao().insert(device.snapshot(enrollmentId))
                    EnrollResult.Success(participant = p, ouraSerial = ouraSerial, ouraDeviceCode = ouraCode,
                        xalgoMac = xalgoMac, xalgoDeviceCode = xalgoCode, showCyclePrediction = showPrediction)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            EnrollResult.Failure(EnrollFailure.INVALID_FORMAT, "入组未完成，请重试或联系研究人员")
        } finally {
            keyBytes.fill(0)
        }
    }

    /**
     * 结束当前入组（D9 第 3 条）：入组记录转入 `participant_history`，设备标记解绑；**不删除任何采集数据**
     * （sample / raw_packet / capture_file / waveform / sync_session / 游标 / 导出记录 / 标签全部保留）。
     * 入组以来有尚未导出的数据时需要先导出，或由研究员确认跳过（[skipExportCheck]）。
     * 该入组的上传令牌与研究密钥**不清除**（D10 #2）：旧入组的数据之后仍可单独导出、上传。
     */
    override suspend fun endEnrollment(skipExportCheck: Boolean): EndEnrollmentResult = enrollmentMutex.withLock {
        val owner = db.participantDao().get()?.enrollmentId
        val result = db.withTransaction {
            val current = db.participantDao().get() ?: return@withTransaction EndEnrollmentResult.NotEnrolled
            val lastExport = db.exportRecordDao().lastRangeEndUtcMs(current.enrollmentId) ?: 0L
            val since = maxOf(lastExport, current.enrolledAtUtcMs)
            val unexportedSince = listOfNotNull(
                db.rawPacketDao().minOwnedAfter(current.enrollmentId, since),
                db.captureFileDao().minOwnedAfter(current.enrollmentId, since),
                db.labelDao().minOwnedAfter(current.enrollmentId, since),
            ).minOrNull()
            if (unexportedSince != null && !skipExportCheck) {
                return@withTransaction EndEnrollmentResult.ExportRequired(unexportedSince)
            }
            val now = System.currentTimeMillis()
            db.participantHistoryDao().insert(
                ParticipantHistoryEntity(
                    code = current.code,
                    consentAtUtcMs = current.consentAtUtcMs,
                    consentVersion = current.consentVersion,
                    serverUrl = current.serverUrl,
                    enrolledAtUtcMs = current.enrolledAtUtcMs,
                    showCyclePrediction = current.showCyclePrediction,
                    endedAtUtcMs = now,
                    endReason = if (unexportedSince != null) "SKIPPED_BY_RESEARCHER" else "NO_UNEXPORTED_DATA",
                    enrollmentId = current.enrollmentId,
                ),
            )
            db.participantDao().deleteAll()
            db.deviceDao().unbindAll(now)
            EndEnrollmentResult.Ended
        }
        if (result == EndEnrollmentResult.Ended && owner != null) {
            // DB revocation already prevents access; startup retries removal after a storage failure.
            try { referencePairings.clearEnrollment(owner) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* purgeInactive retries on every cold start */ }
        }
        result
    }

    private suspend fun ensureDeviceStub(ringType: RingType, key: String, deviceCode: String) {
        val dao = db.deviceDao()
        val now = System.currentTimeMillis()
        // 重新入组：同一枚戒指（mac 唯一）沿用原设备行，重新激活；原有数据与游标保留。
        val existing = when (ringType) {
            RingType.XALGO -> dao.findByMac(key)
            RingType.OURA -> dao.findLatestByType(RingType.OURA)   // 本 App 只有一个 Oura 行（mac 为占位）
        }
        if (existing != null) {
            val updated = existing.copy(
                deviceCode = deviceCode,
                serial = if (ringType == RingType.OURA) key else existing.serial,
                boundAtUtcMs = if (existing.unboundAtUtcMs != null) now else existing.boundAtUtcMs,
                unboundAtUtcMs = null,
            )
            if (updated != existing) dao.update(updated)
            return
        }
        val mac = if (ringType == RingType.XALGO) key else "00:00:00:00:00:00"
        val serial = if (ringType == RingType.OURA) key else null
        dao.insert(
            com.lab.ringcollect.core.db.entity.DeviceEntity(
                ringType = ringType,
                mac = mac,
                serial = serial,
                model = null,
                firmware = null,
                adNamePrefix = null,
                deviceCode = deviceCode,
                boundAtUtcMs = System.currentTimeMillis(),
                unboundAtUtcMs = null,
            ),
        )
    }

    private companion object {
        const val QR_PREFIX = "RINGCOLLECT2:"
    }
}
