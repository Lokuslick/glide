package dev.glide.android.core

import dev.glide.android.model.RiskLevel
import dev.glide.android.model.UiBounds
import dev.glide.android.model.UiElement
import dev.glide.android.model.UiSnapshot
import dev.glide.android.net.GeminiLiveClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlideCoreTest {
    @Test
    fun parsesDslCommandsAndIgnoresProse() {
        val raw = """
            ```dsl
            // comment
            1. SAY "Opening Wi-Fi"
            - TAP #4
            TYPE #2 "hello world"
            SCROLL up #3
            some prose to ignore
            DONE "Finished"
            ```
        """.trimIndent()
        val cmds = ActionProtocol.parseBlock(raw)
        assertEquals(listOf("SAY", "TAP", "TYPE", "SCROLL", "DONE"), cmds.map { it.verb })
        assertEquals(4, cmds[1].targetId)
        assertEquals("hello world", cmds[2].text)
        assertEquals("up", cmds[3].direction)
    }

    @Test
    fun redactsPasswordsOtpsAndCards() {
        val snap = UiSnapshot(
            packageName = "com.example.auth",
            elements = listOf(
                UiElement(1, "EditText", "hunter2", isPassword = true, editable = true, bounds = UiBounds(0, 0, 100, 40)),
                UiElement(2, "TextView", "Your OTP code is 992104"),
                UiElement(3, "TextView", "Card 4532 1234 5678 9010"),
                UiElement(4, "Button", "Continue", clickable = true),
            ),
        )
        val result = SecureFieldMask.redact(snap)
        assertEquals(3, result.maskedCount)
        assertEquals(1, result.maskedBounds.size)
        assertEquals("[REDACTED]", result.snapshot.elements[0].text)
        assertTrue(result.snapshot.elements[1].text.contains("[REDACTED_OTP]"))
        assertTrue(result.snapshot.elements[2].text.contains("[REDACTED_CARD]"))
        assertEquals("Continue", result.snapshot.elements[3].text)
    }

    @Test
    fun classifiesRiskLevelsConsistently() {
        val snap = UiSnapshot(
            packageName = "com.example.shop",
            elements = listOf(
                UiElement(1, "Button", "Pay now", clickable = true),
                UiElement(2, "EditText", "[REDACTED]", isPassword = true, redacted = true),
                UiElement(3, "Button", "Browse", clickable = true),
                UiElement(4, "Button", "Factory reset", clickable = true),
            ),
        )
        val pay = ActionProtocol.parseLine("TAP #1")
        val pwd = ActionProtocol.parseLine("TAP #2")
        val browse = ActionProtocol.parseLine("TAP #3")
        val reset = ActionProtocol.parseLine("TAP #4")
        assertNotNull(pay)
        assertEquals(RiskLevel.CONFIRM_REQUIRED, SafetyGatekeeper.classify(pay!!, snap).level)
        assertEquals(RiskLevel.BLOCKED, SafetyGatekeeper.classify(pwd!!, snap).level)
        assertEquals(RiskLevel.SAFE, SafetyGatekeeper.classify(browse!!, snap).level)
        assertEquals(RiskLevel.BLOCKED, SafetyGatekeeper.classify(reset!!, snap).level)
    }

    @Test
    fun dryRunPlannerMatchesWifiTarget() {
        val snap = UiSnapshot(
            packageName = "com.android.settings",
            elements = listOf(
                UiElement(1, "TextView", "Bluetooth", clickable = true),
                UiElement(2, "TextView", "Wi-Fi", clickable = true),
            ),
        )
        val plan = DryRunPlanner.plan("Tap Wi-Fi", snap)
        assertTrue(plan.any { it.verb == "TAP" && it.targetId == 2 })
        assertTrue(plan.any { it.verb == "DONE" })
    }

    @Test
    fun snapshotFingerprintChangesWhenElementsChange() {
        val a = UiSnapshot(
            packageName = "com.android.settings",
            elements = listOf(UiElement(1, "TextView", "Wi-Fi", clickable = true)),
        )
        val b = UiSnapshot(
            packageName = "com.android.settings",
            elements = listOf(UiElement(1, "TextView", "Bluetooth", clickable = true)),
        )
        assertEquals(a.fingerprint(), a.copy().fingerprint())
        assertTrue(a.fingerprint() != b.fingerprint())
    }

    @Test
    fun migratesDeprecatedGeminiModelsToHelium() {
        assertEquals("gemini-helium", GeminiLiveClient.normalizeModel("models/gemini-2.0-flash-live-001"))
        assertEquals("gemini-helium", GeminiLiveClient.normalizeModel("gemini-2.5-flash"))
        assertEquals("gemini-helium", GeminiLiveClient.normalizeModel(""))
        assertEquals("gemini-3.5-flash-lite", GeminiLiveClient.normalizeModel("models/gemini-3.5-flash-lite"))
    }

    @Test
    fun fallbackChainStartsWithPrimaryAndIncludesFlashLite() {
        val chain = GeminiLiveClient.buildFallbackChain("gemini-3.5-flash-lite")
        assertEquals("gemini-3.5-flash-lite", chain.first())
        assertTrue(chain.contains("gemini-helium"))
        assertTrue(chain.contains("gemini-3.1-flash-lite"))
        assertEquals(chain.size, chain.distinct().size)
    }
}
