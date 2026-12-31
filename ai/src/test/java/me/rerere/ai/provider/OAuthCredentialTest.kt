package me.rerere.ai.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OAuthCredentialTest {
    @Test
    fun `toString never exposes token characters`() {
        val credential = OAuthCredential(
            accessToken = "access-secret-value",
            refreshToken = "refresh-secret-value",
        )

        val text = credential.toString()

        assertTrue(text.contains("accessToken=***"))
        assertTrue(text.contains("refreshToken=***"))
        assertFalse(text.contains("access-secret"))
        assertFalse(text.contains("refresh-secret"))
    }

    @Test
    fun `null refresh token is also redacted`() {
        val text = OAuthCredential(accessToken = "secret-access-token").toString()

        assertTrue(text.contains("accessToken=***"))
        assertTrue(text.contains("refreshToken=***"))
        assertFalse(text.contains("secret-access-token"))
    }
}
