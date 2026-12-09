package com.lab.ringcollect.source.ouraextract

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files

class TarArchiveTest {
    @Test
    fun `extracts a normal file and drops a parent path`() {
        val bytes = "id\t1\n".encodeToByteArray()
        val tar = tarOf(
            "codex_ble/events.tsv" to bytes,
            "../outside.txt" to "no".encodeToByteArray(),
        )
        val root = Files.createTempDirectory("oura-tar").toFile()
        TarArchive.extractFiles(ByteArrayInputStream(tar), root)
        assertEquals("id\t1\n", root.resolve("codex_ble/events.tsv").readText())
        assertEquals(false, root.resolve("outside.txt").exists())
    }

    private fun tarOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for ((name, body) in entries) {
            val header = ByteArray(512)
            name.encodeToByteArray().copyInto(header, endIndex = minOf(name.length, 100))
            "0000644".encodeToByteArray().copyInto(header, 100)
            "0000000".encodeToByteArray().copyInto(header, 108)
            "0000000".encodeToByteArray().copyInto(header, 116)
            body.size.toString(8).padStart(11, '0').encodeToByteArray().copyInto(header, 124)
            "00000000000".encodeToByteArray().copyInto(header, 136)
            repeat(8) { header[148 + it] = ' '.code.toByte() }
            header[156] = '0'.code.toByte()
            "ustar".encodeToByteArray().copyInto(header, 257)
            var sum = 0
            for (b in header) sum += b.toInt() and 0xff
            sum.toString(8).padStart(6, '0').encodeToByteArray().copyInto(header, 148)
            out.write(header)
            out.write(body)
            val pad = (512 - (body.size % 512)) % 512
            if (pad > 0) out.write(ByteArray(pad))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }
}
