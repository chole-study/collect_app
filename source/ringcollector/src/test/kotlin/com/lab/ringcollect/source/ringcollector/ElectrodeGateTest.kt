package com.lab.ringcollect.source.ringcollector

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ElectrodeGateTest {
    @Test
    fun `fit check must finish before collection`() {
        val gate = ElectrodeGate.evaluate(
            ElectrodeReport(
                fitCheckCompleted = false,
                channels = listOf(ElectrodeChannel("鼻托", ElectrodeLevel.GREEN)),
            ),
        )
        assertFalse(gate.allowed)
        assertEquals(ElectrodeBlock.FIT_CHECK_INCOMPLETE, gate.block)
        assertEquals("请先完成电极贴合检测", gate.message)
    }

    @Test
    fun `no electrode frame blocks collection`() {
        val gate = ElectrodeGate.evaluate(
            ElectrodeReport(fitCheckCompleted = true, channels = emptyList()),
        )
        assertFalse(gate.allowed)
        assertEquals(ElectrodeBlock.NO_READING, gate.block)
    }

    @Test
    fun `unknown on every channel is treated as no reading`() {
        val gate = ElectrodeGate.evaluate(
            ElectrodeReport(
                fitCheckCompleted = true,
                channels = listOf(ElectrodeChannel("鼻托", ElectrodeLevel.UNKNOWN)),
            ),
        )
        assertEquals(ElectrodeBlock.NO_READING, gate.block)
    }

    @Test
    fun `green or yellow confirms a required channel`() {
        listOf(ElectrodeLevel.GREEN, ElectrodeLevel.YELLOW).forEach { level ->
            val gate = ElectrodeGate.evaluate(
                ElectrodeReport(
                    fitCheckCompleted = true,
                    channels = listOf(ElectrodeChannel("鼻托", level)),
                ),
            )
            assertTrue(gate.allowed, level.name)
            assertEquals(listOf("鼻托"), gate.confirmedChannels)
        }
    }

    @Test
    fun `red detached or unknown required channel blocks`() {
        listOf(ElectrodeLevel.RED, ElectrodeLevel.DETACHED, ElectrodeLevel.UNKNOWN).forEach { level ->
            val gate = ElectrodeGate.evaluate(
                ElectrodeReport(
                    fitCheckCompleted = true,
                    channels = listOf(
                        ElectrodeChannel("鼻托", ElectrodeLevel.GREEN),
                        ElectrodeChannel("镜腿 EMG1", level),
                    ),
                ),
            )
            assertFalse(gate.allowed, level.name)
            assertEquals(ElectrodeBlock.NOT_CONFIRMED, gate.block)
            assertTrue(gate.message.contains("镜腿 EMG1"))
        }
    }

    @Test
    fun `optional red channel does not block a confirmed required channel`() {
        val gate = ElectrodeGate.evaluate(
            ElectrodeReport(
                fitCheckCompleted = true,
                channels = listOf(
                    ElectrodeChannel("鼻托", ElectrodeLevel.YELLOW),
                    ElectrodeChannel("镜腿 EMG1", ElectrodeLevel.RED, required = false),
                ),
            ),
        )
        assertTrue(gate.allowed)
        assertEquals(listOf("鼻托"), gate.confirmedChannels)
    }

    @Test
    fun `when nothing is required any single fitted channel is enough`() {
        val gate = ElectrodeGate.evaluate(
            ElectrodeReport(
                fitCheckCompleted = true,
                channels = listOf(
                    ElectrodeChannel("鼻托", ElectrodeLevel.RED, required = false),
                    ElectrodeChannel("镜腿 EMG1", ElectrodeLevel.GREEN, required = false),
                ),
            ),
        )
        assertTrue(gate.allowed)
        assertEquals(listOf("镜腿 EMG1"), gate.confirmedChannels)
    }
}
