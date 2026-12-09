package com.lab.ringcollect.feature.export

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MediaStoreLegacyExportsTest {
    private data class Row(val id: Long, val name: String, val path: String, val owner: String?, val file: File)
    private class Provider : ContentProvider() {
        val rows = linkedMapOf<Long, Row>()
        var rejectDelete = false
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/zip"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unused")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("unused")
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
            val columns = projection!!
            return MatrixCursor(columns).apply {
                val id = uri.lastPathSegment?.toLongOrNull()
                for (row in rows.values.filter { id == null || it.id == id }) addRow(columns.map { column ->
                    when (column) {
                        MediaStore.MediaColumns._ID -> row.id
                        MediaStore.MediaColumns.DISPLAY_NAME -> row.name
                        MediaStore.MediaColumns.RELATIVE_PATH -> row.path
                        MediaStore.MediaColumns.OWNER_PACKAGE_NAME -> row.owner
                        else -> error("unexpected column")
                    }
                })
            }
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            if (rejectDelete) 0 else if (rows.remove(uri.lastPathSegment!!.toLong()) != null) 1 else 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(rows.getValue(uri.lastPathSegment!!.toLong()).file, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    private lateinit var context: Context
    private lateinit var provider: Provider
    private lateinit var subject: MediaStoreLegacyExports
    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        provider = Provider()
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { authority = "media" })
        ShadowContentResolver.registerProviderInternal("media", provider)
        subject = MediaStoreLegacyExports(context)
    }
    private fun add(id: Long, name: String = "$id.zip", path: String = "Download/RingCollect/", owner: String? = context.packageName, content: String = "PK synthetic") {
        val file = File(context.cacheDir, "media-$id").apply { writeText(content) }
        provider.rows[id] = Row(id, name, path, owner, file)
    }
    private fun uri(id: Long) = "content://media/external/downloads/$id"

    @Test fun onlyOwnRingCollectZipIsSelectedAndDeleteRevalidatesEveryHint() {
        add(1); add(2, name = "keep.rce"); add(3, path = "Download/Other/"); add(4, owner = "another.app")
        assertEquals(listOf(uri(1)), subject.zipCandidates())
        for (id in 1L..4L) assertTrue(subject.removeZip(uri(id)))
        assertEquals(setOf(2L, 3L, 4L), provider.rows.keys)
        assertTrue(subject.removeZip("content://other/external/downloads/2"))
        assertTrue(subject.removeZip("content://media/external/images/2"))
        assertEquals(3, provider.rows.size)
    }
    @Test fun zeroDeleteWithExistingRowFailsAndNextStartCanRetry() {
        add(1); provider.rejectDelete = true
        assertFalse(subject.removeZip(uri(1))); assertTrue(provider.rows.containsKey(1))
        provider.rejectDelete = false
        assertTrue(subject.removeZip(uri(1))); assertTrue(provider.rows.isEmpty())
        assertTrue(subject.removeZip(uri(1)))
    }
    @Test fun unknownOwnerIsUnresolvedAndRetriedWithoutDeletingOtherAppsFiles() {
        add(1, owner = null); add(2, owner = ""); add(3, owner = "   ")
        add(4, owner = "another.app")
        assertTrue(subject.zipCandidates().isEmpty())
        for (id in 1L..3L) assertFalse(subject.removeZip(uri(id)))
        assertTrue(subject.removeZip(uri(4)))
        assertEquals(setOf(1L, 2L, 3L, 4L), provider.rows.keys)
        add(1); add(2); add(3)
        for (id in 1L..3L) assertTrue(subject.removeZip(uri(id)))
        assertEquals(setOf(4L), provider.rows.keys)
    }

    @Test fun encryptedPayloadWithLegacyExtensionIsPreserved() {
        add(1, content = "RCE encrypted synthetic")
        assertTrue(subject.removeZip(uri(1)))
        assertTrue(provider.rows.containsKey(1))
    }
    @Test fun ownKnownReferenceArchivesAreRemovedAndOtherFilesArePreserved() {
        val name = "oura-ring-events-12345678-1234-1234-1234-123456789abc.zip"
        add(1, name, "Download/OuraCapture")
        add(2, name, "Download/OuraCapture/")
        add(3, name, "Download/OuraCapture/", "other.app")
        add(4, "notes.zip", "Download/OuraCapture/")
        add(5, name, "Download/OuraCapture-other/")
        add(6, name, "Download/OuraCapture/", content = "RCE synthetic encrypted")
        assertEquals(listOf(uri(1), uri(2), uri(6)), subject.zipCandidates())
        for (id in 1L..6L) assertTrue(subject.removeZip(uri(id)))
        assertEquals(setOf(3L, 4L, 5L, 6L), provider.rows.keys)
    }

    @Test fun referenceArchiveUnknownOwnerOrFailedDeleteRemainsUnresolved() {
        val name = "oura-ring-events-12345678-1234-1234-1234-123456789abc.zip"
        add(1, name, "Download/OuraCapture/", owner = null)
        assertFalse(subject.removeZip(uri(1)))
        add(2, name, "Download/OuraCapture/")
        provider.rejectDelete = true
        assertFalse(subject.removeZip(uri(2)))
        provider.rejectDelete = false
        assertTrue(subject.removeZip(uri(2)))
        assertEquals(setOf(1L), provider.rows.keys)
    }

}
