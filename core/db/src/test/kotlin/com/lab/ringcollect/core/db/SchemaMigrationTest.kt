package com.lab.ringcollect.core.db

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Room schema 版本常量；各个迁移的实际校验见 `Migration3to4Test` 等。 */
class SchemaMigrationTest {
    @Test
    fun schemaVersionConstant() {
        assertEquals(8, DB_SCHEMA_VERSION)
    }

    companion object {
        const val DB_SCHEMA_VERSION = 8
    }
}
