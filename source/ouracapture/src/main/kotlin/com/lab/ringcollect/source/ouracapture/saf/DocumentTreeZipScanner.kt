package com.lab.ringcollect.source.ouracapture.saf

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

data class ZipDocument(
    val uriString: String,
    val displayName: String,
    val lastModified: Long,
) {
    val uri: Uri get() = Uri.parse(uriString)
}

/**
 * 在已授权的 `OuraCapture` 目录树中查找 `.zip` 文件（契约 §10.0 自动扫描）。
 */
class DocumentTreeZipScanner @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun listZipFiles(treeUri: Uri): List<ZipDocument> {
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyList()
        val result = mutableListOf<ZipDocument>()
        walk(root, result)
        return result.sortedBy { it.lastModified }
    }

    private fun walk(dir: DocumentFile, out: MutableList<ZipDocument>) {
        for (child in dir.listFiles()) {
            if (child.isDirectory) {
                walk(child, out)
            } else if (child.isFile && child.name?.endsWith(".zip", ignoreCase = true) == true) {
                out.add(
                    ZipDocument(
                        uriString = child.uri.toString(),
                        displayName = child.name ?: "unknown.zip",
                        lastModified = child.lastModified(),
                    ),
                )
            }
        }
    }
}
