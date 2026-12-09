package com.lab.ringcollect.core.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.model.WaveformChunk
import com.lab.ringcollect.core.model.WaveformKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class WaveformOwnershipTest {
    @Test fun samePhysicalDeviceAndHourHaveSeparateOwnerSegments() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val writer=WaveformWriter(context)
        val a=writer.append(listOf(WaveformChunk(1,WaveformKind.XALGO_PPG_RAW,1000,"A-private".toByteArray())),1).single()
        val b=writer.append(listOf(WaveformChunk(1,WaveformKind.XALGO_PPG_RAW,1001,"B-private".toByteArray())),2).single()
        assertTrue(a.path.startsWith("waveform/1/"));assertTrue(b.path.startsWith("waveform/2/"))
        assertFalse(java.io.File(context.filesDir,b.path).readBytes().decodeToString().contains("A-private"))
    }

    @Test fun rejectedBatchBytesCannotBeAbsorbedIntoNextCommittedSegment() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val writer = WaveformWriter(context)
        val rejected = writer.append(listOf(WaveformChunk(1, WaveformKind.XALGO_PPG_RAW, 1000, "REJECTED".toByteArray())), 1).single()
        val committed = writer.append(listOf(WaveformChunk(1, WaveformKind.XALGO_PPG_RAW, 2000, "VALID".toByteArray())), 1).single()
        assertNotEquals("each batch needs an immutable segment", rejected.path, committed.path)
        assertFalse(java.io.File(context.filesDir, committed.path).readBytes().decodeToString().contains("REJECTED"))
    }
}
