package com.lab.ringcollect

import org.junit.Assert.*
import org.junit.Test

class CollectionUpgradeVersionTest {
    @Test fun collectionBuildCanUpgradeInstalledVersionFourWithoutUninstall() {
        assertEquals(5,BuildConfig.VERSION_CODE)
        assertEquals("0.1.4",BuildConfig.VERSION_NAME.removeSuffix("-demo"))
    }
}
