package dev.silver.burble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AiPromptsTest {
    @Test
    fun `empty json returns defaults`() {
        val list = AiPrompts.parse("")
        assertTrue(list.isNotEmpty())
        assertEquals("polish", list.first().id)
    }

    @Test
    fun `round trip preserves prompts and pin state`() {
        val custom = listOf(
            AiPrompt("a", "Short", "Make it short", pinned = true),
            AiPrompt("b", "Translate", "Translate to German", pinned = false),
        )
        val parsed = AiPrompts.parse(AiPrompts.format(custom))
        assertEquals(2, parsed.size)
        assertEquals("a", parsed[0].id)
        assertTrue(parsed[0].pinned)
        assertEquals("b", parsed[1].id)
        assertFalse(parsed[1].pinned)
    }

    @Test
    fun `malformed json falls back to defaults`() {
        val list = AiPrompts.parse("{not valid json")
        assertEquals(AiPrompts.defaults(), list)
    }
}
