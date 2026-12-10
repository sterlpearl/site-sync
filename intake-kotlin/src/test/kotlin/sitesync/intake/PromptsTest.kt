package sitesync.intake

import io.micronaut.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The shared prompts reach the classpath unchanged, and messages are built as intake-service builds them (SPEC 6.9). */
class PromptsTest {
    private val prompts = Prompts(JsonMapper.createDefault())

    @Test
    fun `reads both prompts and their schemas`() {
        assertTrue(prompts.extractSystem.startsWith("You read supplier documents"))
        assertTrue(prompts.matchSystem.startsWith("You match one line"))
        assertEquals(prompts.extractSystem.trimEnd(), prompts.extractSystem)
        assertEquals(listOf("lines"), prompts.extractSchema["required"])
        assertEquals(listOf("sku", "confidence"), prompts.matchSchema["required"])
        assertEquals("extract-v2+match-v1", Prompts.VERSION)
    }

    @Test
    fun `writes the match message byte for byte as intake-service does`() {
        val message = Prompts.matchMessage(
            ExtractedLine("2 cs gloves", "gloves", "2", "cs", null),
            listOf(Candidate("SKU-1", "Nitrile gloves", "box", 10, 0.1)),
        )
        // The same string intake-service's test/prompts.test.ts expects.
        assertEquals(
            """{"line":{"rawText":"2 cs gloves","description":"gloves","unit":"cs","packSize":null},""" +
                """"candidates":[{"sku":"SKU-1","description":"Nitrile gloves","unit":"box","unitsPerCase":10}]}""",
            message,
        )
    }

    @Test
    fun `escapes strings as JSON stringify does`() {
        assertEquals("\"a\\\"b\\\\c\\nd\\u0001é\"", jsonString("a\"b\\c\nd\u0001é"))
    }

    @Test
    fun `wraps the document in tags`() = assertEquals("<document>\nPACKING SLIP 1\n</document>", Prompts.extractMessage("PACKING SLIP 1"))
}
