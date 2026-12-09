package com.lab.ringcollect.ring.xalgo

/** 只写不读的极简 JSON 输出，用于 `decoded_json` / `extra_json`。避免为此引入序列化依赖。 */
internal fun jsonOf(vararg pairs: Pair<String, Any?>): String {
    val sb = StringBuilder()
    writeJson(sb, linkedMapOf(*pairs))
    return sb.toString()
}

internal fun jsonOf(map: Map<String, Any?>): String {
    val sb = StringBuilder()
    writeJson(sb, map)
    return sb.toString()
}

private fun writeJson(sb: StringBuilder, v: Any?) {
    when (v) {
        null -> sb.append("null")
        is Boolean -> sb.append(v)
        is Int, is Long -> sb.append(v.toString())
        is Double -> if (v.isNaN() || v.isInfinite()) sb.append("null") else sb.append(v.toString())
        is Number -> sb.append(v.toString())
        is Map<*, *> -> {
            sb.append('{')
            var first = true
            for ((k, value) in v) {
                if (!first) sb.append(',')
                first = false
                writeString(sb, k.toString())
                sb.append(':')
                writeJson(sb, value)
            }
            sb.append('}')
        }
        is Iterable<*> -> {
            sb.append('[')
            var first = true
            for (e in v) {
                if (!first) sb.append(',')
                first = false
                writeJson(sb, e)
            }
            sb.append(']')
        }
        else -> writeString(sb, v.toString())
    }
}

private fun writeString(sb: StringBuilder, s: String) {
    sb.append('"')
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
    }
    sb.append('"')
}
