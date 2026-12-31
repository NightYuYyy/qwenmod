package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveUpdateCompatTest {
    @Test
    fun mapsMajorVendorsAndSubBrands() {
        assertEquals(LiveUpdateVendor.OPPO, liveUpdateVendorOf("OPPO", "OPPO"))
        assertEquals(LiveUpdateVendor.OPPO, liveUpdateVendorOf("OnePlus", "OnePlus"))
        assertEquals(LiveUpdateVendor.OPPO, liveUpdateVendorOf("realme", "realme"))
        assertEquals(LiveUpdateVendor.VIVO, liveUpdateVendorOf("vivo", "vivo"))
        assertEquals(LiveUpdateVendor.VIVO, liveUpdateVendorOf("iQOO", "iQOO"))
        assertEquals(LiveUpdateVendor.SAMSUNG, liveUpdateVendorOf("samsung", "samsung"))
        assertEquals(LiveUpdateVendor.GOOGLE, liveUpdateVendorOf("Google", "google"))
        assertEquals(LiveUpdateVendor.OTHER, liveUpdateVendorOf("unknown", "unknown"))
    }

    @Test
    fun colorOs16OmitsSubTextWhileOthersKeepIt() {
        assertTrue(colorOsReplacesLiveUpdateDetail(LiveUpdateVendor.OPPO, 36))
        assertFalse(shouldUseLiveUpdateSubText(LiveUpdateVendor.OPPO, 36))
        assertTrue(shouldUseLiveUpdateSubText(LiveUpdateVendor.OPPO, 35))
        assertTrue(shouldUseLiveUpdateSubText(LiveUpdateVendor.VIVO, 36))
        assertTrue(shouldUseLiveUpdateSubText(LiveUpdateVendor.SAMSUNG, 36))
        assertTrue(shouldUseLiveUpdateSubText(LiveUpdateVendor.GOOGLE, 36))
    }
}
