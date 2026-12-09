package com.lab.ringcollect.source.ouraextract

import java.io.File
import java.io.InputStream

/**
 * 只解出一层目录里的普通文件。路径越界或带链接的项会被丢掉。
 */
object TarArchive {
    fun extractFiles(stream: InputStream, root: File) {
        val header = ByteArray(512)
        while (true) {
            if (!readFully(stream, header)) return
            if (header.all { it == 0.toByte() }) return
            val name = text(header, 0, 100)
            val prefix = text(header, 345, 155)
            val path = if (prefix.isEmpty()) name else "$prefix/$name"
            val size = octal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val file = when {
                path.isEmpty() || path.startsWith("/") || ".." in path.split('/') -> null
                type == '5' || type == 'x' || type == 'g' || type == '1' || type == '2' -> null
                else -> File(root, path)
            }
            val padded = ((size + 511) / 512) * 512
            if (file == null) {
                skip(stream, padded)
                continue
            }
            file.parentFile?.mkdirs()
            file.outputStream().use { out ->
                var left = size
                val buf = ByteArray(8192)
                while (left > 0) {
                    val n = stream.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) return
                    out.write(buf, 0, n)
                    left -= n
                }
            }
            skip(stream, padded - size)
        }
    }

    private fun readFully(stream: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = stream.read(buf, off, buf.size - off)
            if (n < 0) return off == 0
            off += n
        }
        return true
    }

    private fun skip(stream: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val n = stream.skip(left)
            if (n <= 0) {
                if (stream.read() < 0) return
                left -= 1
            } else {
                left -= n
            }
        }
    }

    private fun text(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val stop = offset + length
        while (end < stop && header[end] != 0.toByte()) end++
        return header.copyOfRange(offset, end).decodeToString().trim()
    }

    private fun octal(header: ByteArray, offset: Int, length: Int): Long {
        val raw = text(header, offset, length).trim('\u0000', ' ')
        return raw.toLongOrNull(8) ?: 0L
    }
}
