package com.lab.ringcollect.feature.export

import com.lab.ringcollect.feature.export.upload.UploadApiClient
import java.io.File
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UploadApiClientTest {

    @Test
    fun pingReturns204() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            server.start()
            val client = UploadApiClient()
            val base = server.url("/").toString().removeSuffix("/")
            assertTrue(client.ping(base, "tok"))
        }
    }

    @Test
    fun resumableUploadCompletes() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(201).setBody("""{"upload_id":"u1","received_chunks":[]}"""),
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"received_chunks":[],"status":"UPLOADING"}"""),
            )
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"status":"VERIFIED"}"""),
            )
            server.start()
            val dir = File.createTempFile("upload", "").parentFile!!
            val zip = File(dir, "demo.zip").apply { writeBytes(ByteArray(8) { 1 }) }
            val client = UploadApiClient()
            val result = client.uploadFileResumable(
                baseUrl = server.url("/").toString().removeSuffix("/"),
                token = "secret",
                participant = "P001",
                file = zip,
                zipSha256 = "a".repeat(64),
                manifestJson = """{"schema_version":1}""",
            )
            assertEquals("VERIFIED", result.status)
        }
    }
}
