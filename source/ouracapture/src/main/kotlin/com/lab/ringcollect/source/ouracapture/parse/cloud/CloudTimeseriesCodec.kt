package com.lab.ringcollect.source.ouracapture.parse.cloud

import com.github.luben.zstd.Zstd
import java.util.Base64
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
/** 对齐套件 `oura_capture_analyzer.decode_field`。 */
internal object CloudTimeseriesCodec {
    fun decodeSeries(root: JsonObject): Map<String, List<Double>> {
        val series = root["series"]?.jsonObject ?: return emptyMap()
        return series.mapValues { (_, el) -> decodeField(el.jsonObject) }
    }

    private fun decodeField(item: JsonObject): List<Double> {
        val compressed = item["encoded_data"]?.jsonObject?.get("compressed")?.jsonObject ?: return emptyList()
        val kind = compressed.stringField("compression") ?: return emptyList()
        return when (kind) {
            "int_delta_zstd" -> decodeIntDelta(compressed).map { it.toDouble() }
            "float_zstd" -> decodeFloat(compressed)
            else -> emptyList()
        }
    }

    private fun decodeIntDelta(comp: JsonObject): List<Long> {
        val raw = zstdDecode(comp.stringField("raw") ?: return emptyList())
        val count = comp.intField("values_count") ?: 0
        val width = comp.intField("value_bytes") ?: 0
        if (width <= 0) return emptyList()
        val unsigned = comp.boolField("unsigned") == true
        val out = mutableListOf<Long>()
        var acc = 0L
        for (i in 0 until minOf(count, raw.size / width)) {
            val chunk = raw.copyOfRange(i * width, i * width + width)
            val signed = !unsigned || i > 0
            val v = leLong(chunk, signed)
            acc = if (i == 0) v else acc + v
            out += acc
        }
        return out
    }

    private fun decodeFloat(comp: JsonObject): List<Double> {
        val raw = zstdDecode(comp.stringField("raw") ?: return emptyList())
        val count = comp.intField("values_count") ?: 0
        val width = comp.intField("value_bytes") ?: 4
        val out = mutableListOf<Double>()
        for (i in 0 until minOf(count, raw.size / width)) {
            val chunk = raw.copyOfRange(i * width, i * width + width)
            out += when (width) {
                8 -> java.lang.Double.longBitsToDouble(leLong(chunk, signed = false))
                else -> java.lang.Float.intBitsToFloat(leInt(chunk))
            }.toDouble()
        }
        return out
    }

    private fun zstdDecode(b64: String): ByteArray {
        val compressed = Base64.getDecoder().decode(b64)
        val size = Zstd.decompressedSize(compressed).toInt().coerceAtLeast(compressed.size * 4)
        val buf = ByteArray(size)
        val len = Zstd.decompress(buf, compressed)
        return buf.copyOf(len.toInt())
    }

    private fun leInt(bytes: ByteArray): Int =
        (bytes[0].toInt() and 0xff) or
            ((bytes[1].toInt() and 0xff) shl 8) or
            ((bytes.getOrElse(2) { 0 }.toInt() and 0xff) shl 16) or
            ((bytes.getOrElse(3) { 0 }.toInt() and 0xff) shl 24)

    private fun leLong(bytes: ByteArray, signed: Boolean): Long {
        var v = 0L
        for (i in bytes.indices) v = v or ((bytes[i].toLong() and 0xff) shl (8 * i))
        if (signed && bytes.isNotEmpty() && bytes.last() < 0) {
            val extra = 8 - bytes.size
            if (extra > 0) v = v or (-1L shl (8 * bytes.size))
        }
        return v
    }

    private fun JsonObject.stringField(key: String): String? =
        (get(key) as? JsonPrimitive)?.content

    private fun JsonObject.intField(key: String): Int? =
        (get(key) as? JsonPrimitive)?.intOrNull

    private fun JsonObject.boolField(key: String): Boolean? =
        when ((get(key) as? JsonPrimitive)?.content?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
}
