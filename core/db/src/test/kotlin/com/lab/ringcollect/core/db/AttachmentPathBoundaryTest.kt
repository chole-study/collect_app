package com.lab.ringcollect.core.db

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.db.repo.EncryptedAttachmentFileStore
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AttachmentPathBoundaryTest {
    @Test fun siblingWithSamePrefixCannotBeDeletedByAttachmentPath() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val neighbor = File(context.filesDir, "attachments-other/source").apply { parentFile!!.mkdirs(); writeText("keep") }
        val store = EncryptedAttachmentFileStore(context)
        assertThrows(IllegalArgumentException::class.java) { store.delete("attachments-other/source") }
        assertEquals("keep", neighbor.readText())
    }
    @Test fun normalizedTraversalCannotEscapeAttachmentDirectory() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val neighbor = File(context.filesDir, "attachments-other/source").apply { parentFile!!.mkdirs(); writeText("keep") }
        val store = EncryptedAttachmentFileStore(context)
        assertThrows(IllegalArgumentException::class.java) { store.exists("attachments/../attachments-other/source") }
        assertTrue(neighbor.exists())
    }
}
