package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MermaidExportLimitsTest {
    @Test
    fun `accepts normal exported images`() {
        assertTrue(isMermaidImageSizeAllowed(byteCount = 1024, width = 1280, height = 720))
        assertTrue(
            isMermaidImageSizeAllowed(
                byteCount = MAX_MERMAID_EXPORT_BYTES,
                width = MAX_MERMAID_EXPORT_DIMENSION,
                height = 1024,
            )
        )
    }

    @Test
    fun `rejects empty oversized or invalid dimensions`() {
        assertFalse(isMermaidImageSizeAllowed(byteCount = 0, width = 1, height = 1))
        assertFalse(
            isMermaidImageSizeAllowed(
                byteCount = MAX_MERMAID_EXPORT_BYTES + 1,
                width = 1,
                height = 1,
            )
        )
        assertFalse(isMermaidImageSizeAllowed(byteCount = 1024, width = 0, height = 100))
        assertFalse(
            isMermaidImageSizeAllowed(
                byteCount = 1024,
                width = MAX_MERMAID_EXPORT_DIMENSION + 1,
                height = 100,
            )
        )
        assertFalse(
            isMermaidImageSizeAllowed(
                byteCount = 1024,
                width = 5000,
                height = 5000,
            )
        )
    }

    @Test
    fun `base64 length boundary check rejects blank and oversized payloads`() {
        assertFalse(isMermaidBase64LengthAllowed(0))
        assertFalse(isMermaidBase64LengthAllowed(MAX_MERMAID_EXPORT_BASE64_CHARS + 1))
        assertTrue(isMermaidBase64LengthAllowed(1))
        assertTrue(isMermaidBase64LengthAllowed(MAX_MERMAID_EXPORT_BASE64_CHARS))
        assertTrue(decodeMermaidBitmap("") == null)
    }
}
