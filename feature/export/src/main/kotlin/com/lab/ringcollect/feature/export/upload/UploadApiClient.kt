package com.lab.ringcollect.feature.export.upload

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class UploadApiClient(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) {

    fun ping(baseUrl: String, token: String): Boolean {
        val req = Request.Builder()
            .url("$baseUrl/api/v1/ping")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        http.newCall(req).execute().use { resp -> return resp.code == 204 }
    }

    fun createUpload(
        baseUrl: String,
        token: String,
        participant: String,
        file: File,
        zipSha256: String,
        manifestJson: String,
    ): CreateUploadResponse {
        val body = json.encodeToString(
            CreateUploadRequest.serializer(),
            CreateUploadRequest(
                participant = participant,
                fileName = file.name,
                bytes = file.length(),
                sha256 = zipSha256,
                chunkBytes = CHUNK_BYTES,
                manifest = json.parseToJsonElement(manifestJson),
            ),
        ).toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url("$baseUrl/api/v1/uploads")
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 401) throw UploadTokenInvalidException()
            val text = resp.body?.string().orEmpty()
            return json.decodeFromString(CreateUploadResponse.serializer(), text)
        }
    }

    fun status(baseUrl: String, token: String, uploadId: String): UploadStatusResponse {
        val req = Request.Builder()
            .url("$baseUrl/api/v1/uploads/$uploadId")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            return json.decodeFromString(UploadStatusResponse.serializer(), text)
        }
    }

    fun uploadChunk(baseUrl: String, token: String, uploadId: String, index: Int, bytes: ByteArray) {
        val chunkSha = sha256(bytes)
        val req = Request.Builder()
            .url("$baseUrl/api/v1/uploads/$uploadId/chunks/$index")
            .header("Authorization", "Bearer $token")
            .header("X-Chunk-SHA256", chunkSha)
            .put(bytes.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            check(resp.code == 204) { "chunk $index failed: ${resp.code}" }
        }
    }

    fun complete(baseUrl: String, token: String, uploadId: String): CompleteUploadResponse {
        val req = Request.Builder()
            .url("$baseUrl/api/v1/uploads/$uploadId/complete")
            .header("Authorization", "Bearer $token")
            .post("".toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            return json.decodeFromString(CompleteUploadResponse.serializer(), text)
        }
    }

    fun uploadFileResumable(
        baseUrl: String,
        token: String,
        participant: String,
        file: File,
        zipSha256: String,
        manifestJson: String,
    ): CompleteUploadResponse {
        val created = createUpload(baseUrl, token, participant, file, zipSha256, manifestJson)
        if (created.status == "VERIFIED") {
            return CompleteUploadResponse(status = "VERIFIED")
        }
        val uploadId = created.uploadId
        val existing = (created.receivedChunks + status(baseUrl, token, uploadId).receivedChunks).toSet()
        val data = file.readBytes()
        var offset = 0
        var index = 0
        while (offset < data.size) {
            if (index !in existing) {
                val end = minOf(offset + CHUNK_BYTES, data.size)
                uploadChunk(baseUrl, token, uploadId, index, data.copyOfRange(offset, end))
            }
            offset += CHUNK_BYTES
            index++
        }
        return complete(baseUrl, token, uploadId)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val CHUNK_BYTES = 4 * 1024 * 1024
    }
}

@Serializable
data class CreateUploadRequest(
    val participant: String,
    @SerialName("file_name") val fileName: String,
    val bytes: Long,
    val sha256: String,
    @SerialName("chunk_bytes") val chunkBytes: Int,
    val manifest: kotlinx.serialization.json.JsonElement,
)

@Serializable
data class CreateUploadResponse(
    @SerialName("upload_id") val uploadId: String,
    @SerialName("received_chunks") val receivedChunks: List<Int> = emptyList(),
    val status: String? = null,
)

@Serializable
data class UploadStatusResponse(
    @SerialName("received_chunks") val receivedChunks: List<Int>,
    val status: String,
)

@Serializable
data class CompleteUploadResponse(val status: String)
