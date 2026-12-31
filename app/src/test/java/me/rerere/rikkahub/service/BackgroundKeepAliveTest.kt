package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundKeepAliveTest {
    @Test
    fun `detects oem family from manufacturer and brand`() {
        assertEquals(OemFamily.XIAOMI, detectOemFamily("Xiaomi", "Redmi"))
        assertEquals(OemFamily.HUAWEI, detectOemFamily("HUAWEI", "HUAWEI"))
        assertEquals(OemFamily.HONOR, detectOemFamily("HONOR", "HONOR"))
        assertEquals(OemFamily.VIVO, detectOemFamily("vivo", "iQOO"))
        assertEquals(OemFamily.OPPO, detectOemFamily("OPPO", "OPPO"))
        assertEquals(OemFamily.ONEPLUS, detectOemFamily("OnePlus", "OnePlus"))
        assertEquals(OemFamily.REALME, detectOemFamily("realme", "realme"))
        assertEquals(OemFamily.OTHER, detectOemFamily("Google", "google"))
    }

    @Test
    fun `oem specs cover auto start and battery for known vendors and empty for generic`() {
        for (family in listOf(
            OemFamily.XIAOMI,
            OemFamily.HUAWEI,
            OemFamily.HONOR,
            OemFamily.VIVO,
            OemFamily.OPPO,
            OemFamily.ONEPLUS,
            OemFamily.REALME,
        )) {
            val specs = oemIntentSpecs(family)
            assertTrue("$family auto start", specs[KeepAliveShortcut.AUTO_START].orEmpty().isNotEmpty())
            assertTrue("$family battery", specs[KeepAliveShortcut.BATTERY_OPTIMIZATION].orEmpty().isNotEmpty())
            assertEquals(
                "all known specs have action or component",
                true,
                specs.values.flatten().all { it.action != null || (it.componentPackage != null && it.componentClass != null) },
            )
        }
        assertTrue(oemIntentSpecs(OemFamily.OTHER).isEmpty())
        assertFalse(oemIntentSpecs(OemFamily.XIAOMI).isEmpty())
    }
}