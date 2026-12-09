package com.lab.ringcollect.core.db.security

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 上传凭证只存 Android Keystore 包裹的 EncryptedSharedPreferences（契约 §7、§9）。
 * D10 #2：按入组 id 分开存，重新入组不会覆盖旧入组的令牌（旧入组的数据还要能单独导出/上传）。
 */
interface UploadTokenStore {
    suspend fun saveToken(enrollmentId: Long, token: String)

    /** 只读该入组自己的令牌；旧安装缺失时必须重新扫码，不得借用全局凭证。 */
    suspend fun getToken(enrollmentId: Long): String?
    suspend fun clear(enrollmentId: Long)
}

@Singleton
class AndroidUploadTokenStore @Inject constructor(
    @ApplicationContext context: Context,
) : UploadTokenStore {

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

    override suspend fun saveToken(enrollmentId: Long, token: String) {
        check(prefs.edit().putString(key(enrollmentId), token).commit()) {
            "Credential storage failed"
        }
    }

    override suspend fun getToken(enrollmentId: Long): String? =
        prefs.getString(key(enrollmentId), null)

    override suspend fun clear(enrollmentId: Long) {
        prefs.edit().remove(key(enrollmentId)).apply()
    }

    private companion object {
        const val PREFS_NAME = "ringcollect_secure"
        fun key(enrollmentId: Long) = "upload_token_$enrollmentId"
    }
}
