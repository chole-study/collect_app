package com.lab.ringcollect.core.db

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class Migration2to3Test {
    @Test
    fun migration2to3Defined() {
        assertEquals(2, MIGRATION_2_3.startVersion)
        assertEquals(3, MIGRATION_2_3.endVersion)
    }
}
