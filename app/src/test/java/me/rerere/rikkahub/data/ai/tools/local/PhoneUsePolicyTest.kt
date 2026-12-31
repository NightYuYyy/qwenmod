package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.phoneuse.PhoneBounds
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneLayerPolicy
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneWindowLayer
import me.rerere.rikkahub.phoneuse.PhoneWindowSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneUsePolicyTest {
    @Test
    fun `read only actions are automatic`() {
        listOf("observe", "screenshot", "list_apps", "wait").forEach { action ->
            val result = classifyPhoneUseAction(args(action))
            assertEquals(action, PhoneUsePolicyTier.READ_ONLY, result.tier)
            assertFalse(result.needsHostApproval)
        }
    }

    @Test
    fun `ordinary actions require confirmation`() {
        listOf("tap", "swipe", "type", "press", "open_app", "click", "gesture").forEach { action ->
            assertEquals(PhoneUsePolicyTier.CONFIRMATION, classifyPhoneUseAction(args(action)).tier)
        }
    }

    @Test
    fun `unknown action and missing action fail closed`() {
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseAction(args("explode")).tier)
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseAction(buildJsonObject { }).tier)
        assertTrue(classifyPhoneUseAction(args("explode")).mustHandBack)
        assertFalse(classifyPhoneUseAction(args("explode")).needsHostApproval)
    }

    @Test
    fun `password fields always hand back`() {
        val screen = screen(
            element = PhoneElement(
                index = 0, className = "EditText", label = "Password", resourceId = "password_field",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true, password = true, inputType = "password",
            ),
        )
        assertEquals(
            PhoneUseSensitiveReason.PASSWORD,
            classifyPhoneUseRequest(args("type"), screen).reason,
        )
    }

    @Test
    fun `otp fields always hand back`() {
        val screen = screen(
            element = PhoneElement(
                index = 0, className = "EditText", label = "Verification code", resourceId = "otp_code",
                left = 0, top = 0, right = 100, bottom = 100, clickable = false, editable = true,
                scrollable = false, checked = null, focused = true,
            ),
        )
        assertEquals(PhoneUseSensitiveReason.OTP, classifyPhoneUseScreen(screen).reason)
    }

    @Test
    fun `payment and system authorization screens hand back`() {
        val payment = screen(label = "Confirm payment")
        assertEquals(PhoneUseSensitiveReason.PAYMENT, classifyPhoneUseScreen(payment).reason)

        val system = screen(
            label = "Allow access",
            packageName = "com.android.permissioncontroller",
            windowType = PhoneLayerPolicy.TYPE_SYSTEM,
        )
        assertEquals(PhoneUseSensitiveReason.SYSTEM_AUTHORIZATION, classifyPhoneUseScreen(system).reason)
    }

    @Test
    fun `sensitive screen cannot be bypassed by a prior confirmation`() {
        val screen = screen(label = "Enter payment password")
        val decision = classifyPhoneUseRequest(args("tap"), screen)
        assertEquals(PhoneUsePolicyTier.HAND_BACK, decision.tier)
        assertTrue(decision.mustHandBack)
    }

    @Test
    fun `ordinary click labels are not payment or password false positives`() {
        val screen = screen(label = "Click to continue")
        val decision = classifyPhoneUseRequest(args("tap"), screen)
        assertEquals(PhoneUsePolicyTier.CONFIRMATION, decision.tier)
        assertEquals(null, decision.reason)
    }

    @Test
    fun `chrome and ordinary settings are not system authorization surfaces`() {
        listOf("com.android.chrome", "com.android.settings", "com.example.permissionmanager").forEach { packageName ->
            val decision =
                classifyPhoneUseScreen(screen(label = "Unlock article permission", packageName = packageName))
            assertEquals(PhoneUsePolicyTier.CONFIRMATION, decision.tier)
            assertEquals(null, decision.reason)
        }
    }

    @Test
    fun `known OEM authorization packages hand back even with application windows`() {
        val oemPackages = listOf("com.miui.securitycenter", "com.coloros.safecenter", "com.vivo.permissionmanager")
        oemPackages.forEach { packageName ->
            val decision = classifyPhoneUseScreen(
                screen(
                    label = "Allow access",
                    packageName = packageName,
                    windowType = PhoneLayerPolicy.TYPE_APPLICATION
                ),
            )
            assertEquals(PhoneUseSensitiveReason.SYSTEM_AUTHORIZATION, decision.reason)
            assertTrue(decision.mustHandBack)
        }
    }

    @Test
    fun `missing or incomplete screen evidence fails closed`() {
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseRequest(args("tap"), null).tier)
        assertEquals(PhoneUsePolicyTier.UNKNOWN, classifyPhoneUseRequest(args("observe"), null).tier)
        assertTrue(classifyPhoneUseRequest(args("observe"), screen().copy(truncated = true)).mustHandBack)
        assertEquals(
            PhoneUsePolicyTier.UNKNOWN,
            classifyPhoneUseRequest(args("tap"), screen().copy(truncated = true)).tier
        )
        assertEquals(
            PhoneUsePolicyTier.UNKNOWN,
            classifyPhoneUseRequest(args("tap"), screen().copy(omittedCoveredCount = 1)).tier,
        )
    }

    @Test
    fun `read only remains available for observing a sensitive screen`() {
        val screen = screen(label = "Enter verification code")
        assertEquals(PhoneUsePolicyTier.READ_ONLY, classifyPhoneUseRequest(args("observe"), screen).tier)
    }

    @Test
    fun `screenshot of every sensitive screen is handed back`() {
        val sensitiveScreens = listOf(
            screen(label = "Password"),
            screen(label = "Enter verification code"),
            screen(label = "Confirm payment"),
            screen(
                label = "Allow access",
                packageName = "com.android.permissioncontroller",
                windowType = PhoneLayerPolicy.TYPE_SYSTEM,
            ),
            screen(label = "Unlock", packageName = "com.android.systemui"),
        )

        sensitiveScreens.forEach { sensitiveScreen ->
            val decision = classifyPhoneUseRequest(args("screenshot"), sensitiveScreen)
            assertEquals(PhoneUsePolicyTier.HAND_BACK, decision.tier)
            assertTrue(decision.mustHandBack)
        }

        val unknown = classifyPhoneUseRequest(
            args("screenshot"),
            screen().copy(packageName = null, appLabel = null, packages = emptySet()),
        )
        assertEquals(PhoneUsePolicyTier.UNKNOWN, unknown.tier)
        assertTrue(unknown.mustHandBack)
    }

    @Test
    fun `ordinary screenshot remains read only`() {
        val decision = classifyPhoneUseRequest(args("screenshot"), screen(label = "News"))
        assertEquals(PhoneUsePolicyTier.READ_ONLY, decision.tier)
        assertFalse(decision.mustHandBack)
    }

    @Test
    fun `screenshot with unknown screen evidence is handed back`() {
        val decision = classifyPhoneUseRequest(args("screenshot"), null)
        assertEquals(PhoneUsePolicyTier.UNKNOWN, decision.tier)
        assertEquals(PhoneUseSensitiveReason.UNKNOWN_SCREEN, decision.reason)
        assertTrue(decision.mustHandBack)
    }

    @Test
    fun `approval summary redacts typed text`() {
        val summary = phoneUseApprovalSummary(
            "{\"action\":\"type\",\"text\":\"secret-otp-123456\",\"element\":2}",
        )
        assertTrue(summary.contains("text redacted"))
        assertTrue(summary.contains("element #2"))
        assertFalse(summary.contains("secret-otp-123456"))
    }

    @Test
    fun `approval summary preserves labels and submit behavior`() {
        val summary = phoneUseApprovalSummary(
            "{\"action\":\"type\",\"text\":\"秘密\",\"element\":2,\"label\":\"搜索\",\"app\":\"浏览器\",\"submit\":true}",
        )
        assertTrue(summary.contains("搜索"))
        assertTrue(summary.contains("浏览器"))
        assertTrue(summary.contains("submit=true"))
        assertFalse(summary.contains("秘密"))
    }

    @Test
    fun `approval summary excludes echoed input and unexpected output fields`() {
        val summary = phoneUseApprovalSummary(
            """{"action":"type","element":1,"label":"包含秘密","text":"秘密","submit":true,"output":"raw OCR"}""",
        )
        assertTrue(summary.contains("element #1"))
        assertTrue(summary.contains("submit=true"))
        assertFalse(summary.contains("秘密"))
        assertFalse(summary.contains("raw OCR"))
    }

    @Test
    fun `approval summary fails closed for unknown actions`() {
        assertEquals(
            "phone_use action requires confirmation",
            phoneUseApprovalSummary("{\"action\":\"explode\",\"text\":\"secret\"}"),
        )
    }

    private fun args(action: String) = buildJsonObject { put("action", action) }

    private fun screen(
        label: String = "Continue",
        packageName: String = "com.example.app",
        element: PhoneElement = PhoneElement(
            index = 0, className = "Button", label = label, resourceId = null,
            left = 0, top = 0, right = 100, bottom = 100, clickable = true, editable = false,
            scrollable = false, checked = null, focused = false,
        ),
        windowType: Int? = null,
    ) = PhoneScreen(
        packageName = packageName,
        appLabel = "Example",
        packages = setOf(packageName),
        width = 1080,
        height = 2400,
        keyboardVisible = false,
        elements = listOf(element),
        truncated = false,
        windows = windowType?.let {
            listOf(
                PhoneWindowLayer(
                    PhoneWindowSnapshot(
                        id = 1,
                        type = it,
                        layer = 1,
                        packageName = packageName,
                        title = label,
                        focused = true,
                        active = true,
                        bounds = PhoneBounds(0, 0, 1080, 2400),
                    ),
                    z = 0,
                    covered = false,
                ),
            )
        }.orEmpty(),
    )
}
