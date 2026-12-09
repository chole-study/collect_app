package com.lab.ringcollect.core.db.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.lab.ringcollect.core.db.RingCollectDatabase
import com.lab.ringcollect.core.db.requireCurrentEnrollment
import com.lab.ringcollect.core.model.repo.ReferencePairing
import com.lab.ringcollect.core.model.repo.ReferencePairingCipher
import com.lab.ringcollect.core.model.repo.ReferencePairingStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/** Legacy names are compatibility identifiers, never UI text. No global key is used by ordinary load. */
@Singleton
class AndroidReferencePairingStore @Inject constructor(
    @ApplicationContext context: Context,
    private val db: RingCollectDatabase,
) : ReferencePairingStore {
    private val prefs = context.getSharedPreferences("reference_pairing_v2", Context.MODE_PRIVATE)
    private val legacy = context.getSharedPreferences(ReferenceLegacyIdentifiers.preferences, Context.MODE_PRIVATE)
    private fun entry(owner: Long, slot: String) = "$owner|$slot"
    private fun cipher() = ReferencePairingCipher(wrappingKey())
    override suspend fun load(enrollmentId: Long, slot: String): ReferencePairing? {
        db.requireCurrentEnrollment(enrollmentId)
        val encoded = prefs.getString(entry(enrollmentId, slot), null) ?: return null
        val pair = cipher().open(enrollmentId, slot, Base64.getDecoder().decode(encoded))
        try { db.requireCurrentEnrollment(enrollmentId) } catch (t: Throwable) { pair.clear(); throw t }
        return pair
    }
    override suspend fun save(enrollmentId: Long, slot: String, value: ReferencePairing) {
        db.requireCurrentEnrollment(enrollmentId)
        val encoded = Base64.getEncoder().encodeToString(cipher().seal(enrollmentId, slot, value))
        check(prefs.edit().putString(entry(enrollmentId, slot), encoded).commit()) { "Pairing storage unavailable" }
        try { db.requireCurrentEnrollment(enrollmentId) } catch (t: Throwable) {
            prefs.edit().remove(entry(enrollmentId, slot)).commit()
            throw t
        }
    }
    override suspend fun remove(enrollmentId: Long, slot: String) {
        check(prefs.edit().remove(entry(enrollmentId, slot)).commit()) { "Pairing cleanup pending" }
    }
    override suspend fun clearEnrollment(enrollmentId: Long) {
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith("$enrollmentId|") }.forEach(edit::remove)
        check(edit.commit()) { "Pairing cleanup pending" }
    }
    override suspend fun purgeInactive() {
        val active = db.participantDao().get()?.enrollmentId
        prefs.all.keys.mapNotNull { it.substringBefore('|').toLongOrNull() }.toSet()
            .filter { it != active }.forEach { clearEnrollment(it) }
    }
    private fun oldSlot(slot: String) = if (slot.startsWith("identity:")) ReferenceLegacyIdentifiers.identityPrefix + slot.removePrefix("identity:") else slot
    override suspend fun legacyForAssociation(enrollmentId: Long, slots: List<String>): ByteArray? {
        db.requireCurrentEnrollment(enrollmentId)
        val candidates = slots.map(::oldSlot).distinct().filter { legacy.contains(it) }
        if (candidates.isEmpty()) return null
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(ReferenceLegacyIdentifiers.wrappingKeyAlias, null) as? SecretKey ?: return null
        val values = mutableListOf<ByteArray>()
        try {
            for (slot in candidates) {
                val bytes = Base64.getDecoder().decode(legacy.getString(slot, null) ?: continue)
                require(bytes.size >= 28)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                cipher.updateAAD(slot.encodeToByteArray())
                values += cipher.doFinal(bytes.copyOfRange(12, bytes.size))
            }
            require(values.isNotEmpty() && values.all { it.size == 16 && it.contentEquals(values.first()) })
            db.requireCurrentEnrollment(enrollmentId)
            return values.first().copyOf()
        } finally { values.forEach { it.fill(0) } }
    }
    override suspend fun clearLegacyAssociation(enrollmentId: Long, slots: List<String>) {
        db.requireCurrentEnrollment(enrollmentId)
        val edit = legacy.edit()
        slots.map(::oldSlot).distinct().forEach(edit::remove)
        check(edit.commit()) { "Legacy pairing cleanup pending" }
    }
    private fun wrappingKey(): SecretKey {
        val alias = "reference-pairing-v2-encryption"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
}
