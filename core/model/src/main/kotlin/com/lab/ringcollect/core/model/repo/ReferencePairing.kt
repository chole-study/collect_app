package com.lab.ringcollect.core.model.repo

import javax.crypto.SecretKey
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

class ReferencePairing(val key: ByteArray, val startCursor: Long?, val lastSeenCursor: Long? = null) {
    fun clear() = key.fill(0)
    override fun toString() = "ReferencePairing(redacted)"
}

/** Versioned envelope; Android storage supplies a Keystore-backed wrapping key. */
class ReferencePairingCipher(private val wrappingKey: SecretKey) {
    private fun aad(owner: Long, slot: String): ByteArray {
        require(owner > 0 && slot.isNotBlank() && slot.length <= 128)
        return "reference-pairing-v2|$owner|$slot".encodeToByteArray()
    }
    fun seal(enrollmentId: Long, slot: String, value: ReferencePairing): ByteArray {
        require(value.key.size == 16)
        require(value.startCursor == null || value.startCursor in 0..0xffffffffL)
        require(value.lastSeenCursor == null || value.lastSeenCursor in 0..0xffffffffL)
        val plain = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use {
                it.writeInt(2); it.write(value.key)
                it.writeLong(value.startCursor ?: -1L); it.writeLong(value.lastSeenCursor ?: -1L)
            }
        }.toByteArray()
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, wrappingKey)
            cipher.updateAAD(aad(enrollmentId, slot))
            cipher.iv + cipher.doFinal(plain)
        } finally { plain.fill(0) }
    }
    fun open(enrollmentId: Long, slot: String, bytes: ByteArray): ReferencePairing {
        require(bytes.size == 12 + 36 + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(aad(enrollmentId, slot))
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        return try {
            DataInputStream(ByteArrayInputStream(plain)).use {
                require(it.readInt() == 2)
                val key = ByteArray(16).also(it::readFully)
                val start = it.readLong(); val last = it.readLong()
                if (start !in -1..0xffffffffL || last !in -1..0xffffffffL) {
                    key.fill(0); error("Pairing storage unavailable")
                }
                ReferencePairing(key, start.takeIf { n -> n >= 0 }, last.takeIf { n -> n >= 0 })
            }
        } finally { plain.fill(0) }
    }
}

interface ReferencePairingStore {
    suspend fun load(enrollmentId: Long, slot: String): ReferencePairing?
    suspend fun save(enrollmentId: Long, slot: String, value: ReferencePairing)
    suspend fun remove(enrollmentId: Long, slot: String)
    suspend fun clearEnrollment(enrollmentId: Long)
    suspend fun legacyForAssociation(enrollmentId: Long, slots: List<String>): ByteArray? = null
    suspend fun purgeInactive() = Unit
    suspend fun clearLegacyAssociation(enrollmentId: Long, slots: List<String>) = Unit
    object Unavailable : ReferencePairingStore {
        override suspend fun load(enrollmentId: Long, slot: String): ReferencePairing? = null
        override suspend fun save(enrollmentId: Long, slot: String, value: ReferencePairing): Unit = error("Pairing storage unavailable")
        override suspend fun remove(enrollmentId: Long, slot: String) = Unit
        override suspend fun clearEnrollment(enrollmentId: Long) = Unit
    }
}
