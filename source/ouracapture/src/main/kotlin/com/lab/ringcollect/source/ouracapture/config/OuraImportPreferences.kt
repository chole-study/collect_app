package com.lab.ringcollect.source.ouracapture.config

import android.content.Context
import android.net.Uri
import com.lab.ringcollect.core.model.OuraImportMode
import com.lab.ringcollect.source.ouracapture.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** 自动扫描开关与 SAF 持久授权 URI（契约 §10.0、D3）。 */
@Singleton
class OuraImportPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun importMode(): OuraImportMode {
        val stored = prefs.getString(KEY_MODE, null)
        if (stored != null) {
            return runCatching { OuraImportMode.valueOf(stored) }.getOrDefault(defaultMode())
        }
        return defaultMode()
    }

    fun setImportMode(mode: OuraImportMode) {
        prefs.edit().putString(KEY_MODE, mode.name).apply()
    }

    fun treeUri(): Uri? = prefs.getString(KEY_TREE_URI, null)?.let { Uri.parse(it) }

    fun setTreeUri(uri: Uri?) {
        prefs.edit().apply {
            if (uri == null) remove(KEY_TREE_URI) else putString(KEY_TREE_URI, uri.toString())
        }.apply()
    }

    fun lastSuccessfulImportUtcMs(): Long? {
        val v = prefs.getLong(KEY_LAST_IMPORT, -1L)
        return if (v < 0) null else v
    }

    fun setLastSuccessfulImportUtcMs(utcMs: Long) {
        prefs.edit().putLong(KEY_LAST_IMPORT, utcMs).apply()
    }

    fun isAutoScanEnabled(): Boolean =
        importMode() == OuraImportMode.AUTO_SCAN && treeUri() != null

    private fun defaultMode(): OuraImportMode =
        when (BuildConfig.DEFAULT_OURA_IMPORT_MODE) {
            "AUTO_SCAN" -> OuraImportMode.AUTO_SCAN
            else -> OuraImportMode.MANUAL_ONLY
        }

    companion object {
        private const val PREFS_NAME = "oura_capture_import"
        private const val KEY_MODE = "import_mode"
        private const val KEY_TREE_URI = "tree_uri"
        private const val KEY_LAST_IMPORT = "last_import_utc_ms"
    }
}
