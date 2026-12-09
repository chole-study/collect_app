package com.lab.ringcollect.core.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * XALGO 绑定凭证（`auth_id`，16 字节）。**只进 Android Keystore 包裹的加密存储**，不进数据库、不进导出包、不进日志。
 * 以 MAC 为键：解绑、重新入组后重新绑定同一枚戒指仍使用同一 `auth_id`，戒指不会判定为"被其他手机绑定"。
 */
interface XalgoCredentialStore {
    /** Confirmed credentials only; returned arrays must be defensive copies. */
    fun get(mac: String): ByteArray?
    fun has(mac: String): Boolean = get(mac) != null
    /** An unconfirmed intent is not authority to publish/sync a bound device. */
    fun getPending(mac: String): ByteArray?
    /** Must return only after durable persistence; callers repeat this before every bind attempt. */
    fun savePending(mac: String, authId: ByteArray)
    /** Confirm this ID and clear its pending slot atomically. */
    fun save(mac: String, authId: ByteArray)
    /** Explicit removal clears both confirmed and pending slots. */
    fun remove(mac: String)
}

internal fun normalizeMac(mac: String): String = mac.trim().uppercase().replace('-', ':')

@Singleton
class AndroidXalgoCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : XalgoCredentialStore {

    private val prefs by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "ringcollect_xalgo_credentials",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private val storage by lazy { PreferenceXalgoCredentials(prefs) }
    override fun get(mac: String): ByteArray? = storage.get(mac)
    override fun getPending(mac: String): ByteArray? = storage.getPending(mac)
    override fun savePending(mac: String, authId: ByteArray) = storage.savePending(mac, authId)
    override fun save(mac: String, authId: ByteArray) = storage.save(mac, authId)
    override fun remove(mac: String) = storage.remove(mac)
}

/** The Android wrapper always supplies EncryptedSharedPreferences, never plaintext preferences.
 * Cached logical state prevents commit(false)'s already-mutated memory cache from presenting an
 * uncommitted promotion as confirmed, or hiding the previously durable pending intent.
 */
internal class PreferenceXalgoCredentials(private val prefs: SharedPreferences) : XalgoCredentialStore {
    private class State(var confirmed: ByteArray?, var pending: ByteArray?)
    private val states = HashMap<String, State>()

    private fun state(mac: String): State = states.getOrPut(normalizeMac(mac)) {
        State(decode(prefs.getString(key(mac), null)), decode(prefs.getString(pendingKey(mac), null)))
    }

    @Synchronized override fun get(mac: String): ByteArray? = state(mac).confirmed?.copyOf()
    @Synchronized override fun getPending(mac: String): ByteArray? = state(mac).pending?.copyOf()

    @Synchronized override fun savePending(mac: String, authId: ByteArray) {
        require(authId.size == 16) { "auth_id must be 16 bytes" }
        val state = state(mac)
        check(state.confirmed == null) { "credential already confirmed" }
        check(state.pending == null || state.pending!!.contentEquals(authId)) { "pending credential mismatch" }
        // Retaining an unconfirmed in-memory intent after a failed commit is safe: the repository
        // must successfully savePending again before connecting/sending, never trust its presence.
        state.pending = authId.copyOf()
        check(editFromLogicalState().commit()) { "pending credential write failed" }
    }

    @Synchronized override fun save(mac: String, authId: ByteArray) {
        require(authId.size == 16) { "auth_id must be 16 bytes" }
        val state = state(mac)
        check(state.confirmed == null || state.confirmed!!.contentEquals(authId)) { "confirmed credential mismatch" }
        check(state.pending == null || state.pending!!.contentEquals(authId)) { "pending credential mismatch" }
        // One disk commit: a failed promotion must leave the durable pending slot recoverable.
        check(editFromLogicalState().putString(key(mac), toHex(authId)).remove(pendingKey(mac)).commit()) { "credential write failed" }
        state.confirmed?.fill(0)
        state.confirmed = authId.copyOf()
        state.pending?.fill(0)
        state.pending = null
    }

    @Synchronized override fun remove(mac: String) {
        val state = state(mac)
        check(editFromLogicalState().remove(key(mac)).remove(pendingKey(mac)).commit()) { "credential removal failed" }
        state.confirmed?.fill(0); state.pending?.fill(0)
        state.confirmed = null; state.pending = null
    }

    private fun key(mac: String) = "xalgo_auth_id_" + normalizeMac(mac).replace(":", "")
    private fun pendingKey(mac: String) = "xalgo_pending_auth_id_" + normalizeMac(mac).replace(":", "")
    // SharedPreferences commits the whole in-memory map. A later write for another MAC must
    // not accidentally persist a promotion that previously returned false. Restore every
    // loaded logical slot into this editor before applying the intended atomic mutation.
    private fun editFromLogicalState(): SharedPreferences.Editor = prefs.edit().also { editor ->
        states.forEach { (mac, state) ->
            state.confirmed?.let { editor.putString(key(mac), toHex(it)) } ?: editor.remove(key(mac))
            state.pending?.let { editor.putString(pendingKey(mac), toHex(it)) } ?: editor.remove(pendingKey(mac))
        }
    }
    private fun toHex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun fromHex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
    private fun decode(s: String?): ByteArray? = s?.let { runCatching { fromHex(it) }.getOrNull() }?.takeIf { it.size == 16 }
}

/** 测试用内存实现。 */
class InMemoryXalgoCredentialStore : XalgoCredentialStore {
    private val map = ConcurrentHashMap<String, ByteArray>()
    private val pending = ConcurrentHashMap<String, ByteArray>()
    @Synchronized override fun get(mac: String): ByteArray? = map[normalizeMac(mac)]?.copyOf()
    @Synchronized override fun getPending(mac: String): ByteArray? = pending[normalizeMac(mac)]?.copyOf()
    @Synchronized override fun savePending(mac: String, authId: ByteArray) {
        require(authId.size == 16)
        val normalized = normalizeMac(mac)
        check(map[normalized] == null) { "credential already confirmed" }
        check(pending[normalized]?.contentEquals(authId) != false) { "pending credential mismatch" }
        pending[normalized] = authId.copyOf()
    }
    @Synchronized override fun save(mac: String, authId: ByteArray) {
        require(authId.size == 16)
        val normalized = normalizeMac(mac)
        check(map[normalized]?.contentEquals(authId) != false) { "confirmed credential mismatch" }
        check(pending[normalized]?.contentEquals(authId) != false) { "pending credential mismatch" }
        map[normalized] = authId.copyOf()
        pending.remove(normalized)?.fill(0)
    }
    @Synchronized override fun remove(mac: String) {
        map.remove(normalizeMac(mac))?.fill(0)
        pending.remove(normalizeMac(mac))?.fill(0)
    }
}
