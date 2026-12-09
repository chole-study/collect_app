package com.lab.ringcollect.feature.export

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** No general Downloads scan/deletion; only this package's historical RingCollect ZIP copies. */
@Singleton
class MediaStoreLegacyExports @Inject constructor(@ApplicationContext private val context: Context) : LegacyPublicExports {
    private val resolver get() = context.contentResolver
    private val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    private val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.OWNER_PACKAGE_NAME)

    override fun zipCandidates(): List<String> = buildList {
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?, ?, ?) AND ${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?"
        checkNotNull(resolver.query(collection, projection, selection,
            arrayOf("Download/RingCollect", "Download/RingCollect/", "Download/OuraCapture", "Download/OuraCapture/", context.packageName), null)).use { cursor ->
            while (cursor.moveToNext()) {
                if (isOwnedLegacyZip(cursor.getString(1), cursor.getString(2), cursor.getString(3), context.packageName))
                    add(ContentUris.withAppendedId(collection, cursor.getLong(0)).toString())
            }
        }
    }

    override fun removeZip(uri: String): Boolean {
        val parsed = Uri.parse(uri)
        if (parsed.scheme != "content" || parsed.authority != "media" || parsed.query != null || parsed.fragment != null) return true
        val parts = parsed.pathSegments
        if (parts.size != 3 || parts[0] !in setOf("external", "external_primary") || parts[1] != "downloads" || parts[2].toLongOrNull() == null) return true
        val owned = checkNotNull(resolver.query(parsed, projection, null, null, null)).use { cursor ->
            if (!cursor.moveToFirst()) return true
            val name = cursor.getString(1)
            val path = cursor.getString(2)
            val owner = cursor.getString(3)
            // A saved URI with missing ownership is unresolved, not permission to delete.
            if (isLegacyZipLocation(name, path) && owner.isNullOrBlank()) return false
            isOwnedLegacyZip(name, path, owner, context.packageName)
        }
        if (!owned) return true
        checkNotNull(resolver.openInputStream(parsed)).use { if (hasRceMagic(it)) return true }
        resolver.delete(parsed, null, null)
        // delete=0 is not proof of absence. Query again before counting success.
        return checkNotNull(resolver.query(parsed, arrayOf(MediaStore.MediaColumns._ID), null, null, null)).use { !it.moveToFirst() }
    }
}

internal fun isOwnedLegacyZip(name: String?, relativePath: String?, owner: String?, packageName: String): Boolean =
    owner == packageName && isLegacyZipLocation(name, relativePath)

private val referenceLegacyName = Regex("oura-ring-events-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.zip", RegexOption.IGNORE_CASE)

private fun isLegacyZipLocation(name: String?, path: String?): Boolean = when (path) {
    "Download/RingCollect", "Download/RingCollect/" -> name?.endsWith(".zip", true) == true
    "Download/OuraCapture", "Download/OuraCapture/" -> name != null && referenceLegacyName.matches(name)
    else -> false
}
