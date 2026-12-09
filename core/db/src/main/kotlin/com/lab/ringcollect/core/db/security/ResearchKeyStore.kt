package com.lab.ringcollect.core.db.security

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 研究密钥（导出 AES 用）只存 Keystore 包裹的偏好；不得写日志、不得进入导出包。
 * D10 #2：按入组 id 分开存，旧入组的导出仍用它自己的密钥。
 */
interface ResearchKeyStore {
    suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String)

    /** 只读该入组自己的密钥；旧安装缺失时必须重新扫码，不得借用全局凭证。 */
    suspend fun getKeyBytes(enrollmentId: Long): ByteArray?
    suspend fun clear(enrollmentId: Long)

    companion object {
        const val AES_KEY_BYTES = 32
    }
}

@Singleton
class AndroidResearchKeyStore @Inject constructor(
    @ApplicationContext context: Context,
) : ResearchKeyStore {

    private val prefs by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override suspend fun saveKeyBase64Url(enrollmentId: Long, encoded: String) {
        check(prefs.edit().putString(key(enrollmentId), encoded.trim()).commit()) {
            "Credential storage failed"
        }
    }

    override suspend fun getKeyBytes(enrollmentId: Long): ByteArray? {
        val raw = prefs.getString(key(enrollmentId), null) ?: return null
        return try {
            val bytes = Base64.getUrlDecoder().decode(raw)
            if (bytes.size != ResearchKeyStore.AES_KEY_BYTES) {
                bytes.fill(0)
                null
            } else bytes
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun clear(enrollmentId: Long) {
        prefs.edit().remove(key(enrollmentId)).apply()
    }

    companion object {
        private const val PREFS_NAME = "ringcollect_secure"
        private fun key(enrollmentId: Long) = "research_key_$enrollmentId"
    }
}
