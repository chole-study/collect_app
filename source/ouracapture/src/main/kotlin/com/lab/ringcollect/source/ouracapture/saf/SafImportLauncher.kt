package com.lab.ringcollect.source.ouracapture.saf

import android.net.Uri

/**
 * 由 `:app` 通过 Activity Result 实现（`ACTION_OPEN_DOCUMENT` / `OPEN_DOCUMENT_TREE`）。
 * 默认实现返回 null，便于在未接 UI 时编译通过。
 */
interface SafImportLauncher {
    suspend fun openZipDocument(): Uri?
    suspend fun openOuraCaptureTree(): Uri?
}

/** WP6 接入前占位：手动导入会触发 [com.lab.ringcollect.core.model.SyncError.OURA_CAPTURE_IMPORT_CANCELLED]。 */
class NoOpSafImportLauncher @javax.inject.Inject constructor() : SafImportLauncher {
    override suspend fun openZipDocument(): Uri? = null
    override suspend fun openOuraCaptureTree(): Uri? = null
}
