package com.lab.ringcollect.source.ouracapture.parse.ble

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.lab.ringcollect.core.model.CaptureFileRef
import com.lab.ringcollect.source.ouracapture.parse.FileCaptureFileReader
import com.lab.ringcollect.source.ouracapture.store.InMemoryCaptureFileIndex
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest=Config.NONE,sdk=[33])
class BleSnapshotReliabilityTest {
    @Test fun oldEventsAndRewrittenPayloadStayBoundToTheirImmutableImportDirectories() {
        val context: Context=ApplicationProvider.getApplicationContext()
        val root=File(context.filesDir,"oura_capture")
        val index=InMemoryCaptureFileIndex()
        fun seed(path:String,version:Int,local:String,bytes:ByteArray):CaptureFileRef {
            val f=File(root,local);f.parentFile!!.mkdirs();f.writeBytes(bytes)
            return CaptureFileRef(1,path,version,local,bytes.size.toLong(),"synthetic",enrollmentId=1,exportEligible=true).also { index.recordFile(it,1) }
        }
        val row="direction\tlen\tpayload_offset\tepoch_ms\nRX_NOTIFY\t1\t0\t1700000000000\n".toByteArray()
        val old=seed(BleEventsParser.EVENTS_PATH,1,"1/importA/events",row)
        seed(BleEventsParser.PAYLOADS_PATH,7,"1/importA/payload",byteArrayOf(7))
        seed(BleEventsParser.PAYLOADS_PATH,8,"1/importB/payload",byteArrayOf(99))
        val parser=BleEventsParser(FileCaptureFileReader(context,index))
        assertEquals(7,parser.parse(old,null).rawPackets.single().payload.single().toInt())
        val missing=seed(BleEventsParser.EVENTS_PATH,2,"1/importC/events",row)
        try { parser.parse(missing,null);fail("missing same-import payload must remain pending") }
        catch (expected:IllegalStateException) { assertTrue(expected.message!!.contains("snapshot")) }
    }
}
