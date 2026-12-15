package com.skyvpn.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OneRingTest {

    @Test
    fun parsesValidValue() {
        val parts = OneRing.parse("onering:origin.example:cover.example")
        assertNotNull(parts)
        assertEquals("origin.example", parts!!.origin)
        assertEquals("cover.example", parts.cover)
    }

    @Test
    fun ordinarySniIsNotOneRing() {
        assertFalse(OneRing.isOneRing("origin.example"))
        assertNull(OneRing.parse("origin.example"))
        assertNull(OneRing.parse(""))
    }

    @Test
    fun rejectsMalformedValues() {
        // Mirrors the malformed inputs rejected by the core's parseOneRing tests.
        val malformed = listOf(
            "onering:",
            "onering:origin.example",
            "onering::cover.example",
            "onering:origin.example:",
            "onering:origin.example:cover.example:extra",
            "onering:127.0.0.1:cover.example",
            "onering:-bad.example:cover.example",
            "onering:origin.example:bad/name",
            "onering:" + "a".repeat(64) + ":cover.example"
        )
        malformed.forEach { value ->
            assertTrue(value, OneRing.isOneRing(value))
            assertNull(value, OneRing.parse(value))
        }
    }
}
