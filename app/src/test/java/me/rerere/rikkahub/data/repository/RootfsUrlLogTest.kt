package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class RootfsUrlLogTest {
    @Test
    fun `keeps scheme host port and path but drops credentials query and fragment`() {
        assertEquals(
            "https://example.com:8443/rootfs/ubuntu.tar.gz",
            rootfsUrlForLog("https://user:pass@example.com:8443/rootfs/ubuntu.tar.gz?token=secret#fragment"),
        )
    }

    @Test
    fun `invalid url does not leak raw text`() {
        assertEquals("<invalid-url>", rootfsUrlForLog("not a url?token=secret"))
    }
}
