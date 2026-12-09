package com.lab.ringcollect.core.db

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Migration1to2Test {
    @Test
    fun migration1to2Defined() {
        assertEquals(1, MIGRATION_1_2.startVersion)
        assertEquals(2, MIGRATION_1_2.endVersion)
    }
}
