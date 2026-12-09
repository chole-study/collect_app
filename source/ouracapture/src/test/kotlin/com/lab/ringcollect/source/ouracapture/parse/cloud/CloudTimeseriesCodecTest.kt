package com.lab.ringcollect.source.ouracapture.parse.cloud

import com.github.luben.zstd.Zstd
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CloudTimeseriesCodecTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `decodes int_delta_zstd timestamps`() {
        val raw = ByteArray(16)
        fun writeLeLong(offset: Int, v: Long) {
            var x = v
            for (b in 0 until 8) {
                raw[offset + b] = (x and 0xff).toByte()
                x = x ushr 8
            }
        }
        writeLeLong(0, 1_700_000_000_000L)
        writeLeLong(8, 3_000L)
        val compressed = Zstd.compress(raw)
        val b64 = Base64.getEncoder().encodeToString(compressed)
        val root = buildJsonObject {
            put(
                "series",
                buildJsonObject {
                    put(
                        "timestamp",
                        buildJsonObject {
                            put(
                                "encoded_data",
                                buildJsonObject {
                                    put(
                                        "compressed",
                                        buildJsonObject {
                                            put("compression", "int_delta_zstd")
                                            put("raw", b64)
                                            put("values_count", 2)
                                            put("value_bytes", 8)
                                            put("unsigned", true)
                                        },
                                    )
                                },
                            )
                        },
                    )
                    put(
                        "steps",
                        buildJsonObject {
                            put(
                                "encoded_data",
                                buildJsonObject {
                                    put(
                                        "compressed",
                                        buildJsonObject {
                                            put("compression", "int_delta_zstd")
                                            put("raw", b64)
                                            put("values_count", 2)
                                            put("value_bytes", 8)
                                            put("unsigned", false)
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }
        val decoded = CloudTimeseriesCodec.decodeSeries(root as JsonObject)
        assertEquals(2, decoded["timestamp"]?.size)
        assertEquals(1_700_000_000_000.0, decoded["timestamp"]?.get(0))
        assertEquals(1_700_000_003_000.0, decoded["timestamp"]?.get(1))
    }
}
