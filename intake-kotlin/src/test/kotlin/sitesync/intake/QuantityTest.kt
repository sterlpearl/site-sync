package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/** SPEC 9.17, held to intake-service's cases (contract/quantity-cases.json) and its unit tests. */
class QuantityTest {

    @TestFactory
    fun `shared quantity cases`(): List<DynamicTest> {
        val file = javaClass.getResourceAsStream("/quantity-cases.json")!!.use {
            JsonMapper.createDefault().readValue(it.readBytes(), Argument.mapOf(String::class.java, Any::class.java))!!
        }
        val cases = file["cases"] as List<*>
        check(cases.size >= 20)
        return cases.map { entry ->
            val c = entry as Map<*, *>
            val item = c["item"] as Map<*, *>
            DynamicTest.dynamicTest(c["why"] as String) {
                val result = Quantity.compute(c["count"] as String, c["unit"] as String, c["packSize"] as String?, item["unit"] as String, (item["packSize"] as Number?)?.toInt())
                val expected = (c["quantity"] as Number?)?.toLong()
                if (expected == null) {
                    assert(result is QuantityResult.Failed) { "expected a failure, got $result" }
                } else {
                    assertEquals(QuantityResult.Ok(expected), result)
                }
            }
        }
    }

    private fun <T> cases(vararg pairs: Pair<String, T>, check: (String, T) -> Unit) =
        pairs.map { (text, expected) -> DynamicTest.dynamicTest("\"$text\"") { check(text, expected) } }

    @TestFactory
    fun `reads counts`() = cases("2" to 2L, " 24 " to 24L, "1,000" to 1000L, "two" to 2L, "Twelve" to 12L, "a dozen" to 12L) { text, n ->
        assertEquals(n, Quantity.parseCount(text))
    }

    @TestFactory
    fun `rejects counts`() = listOf("2.5", "1,00", "-3", "some", "2 cases", "", "99999999999999999999").map {
        DynamicTest.dynamicTest("\"$it\"") { assertNull(Quantity.parseCount(it)) }
    }

    @TestFactory
    fun `reads pack sizes`() = cases(
        "12" to 12L, "12ct" to 12L, "12 ct" to 12L, "case/12" to 12L, "12/cs" to 12L, "12 per case" to 12L,
        "pack of 100" to 100L, "dozen" to 12L, "1,000" to 1000L,
    ) { text, n -> assertEquals(n, Quantity.parsePackSize(text)) }

    @TestFactory
    fun `rejects pack sizes`() = listOf("4 x 6", "2.5 kg", "assorted", "").map {
        DynamicTest.dynamicTest("\"$it\"") { assertNull(Quantity.parsePackSize(it)) }
    }

    @TestFactory
    fun `normalizes units`() = cases(
        "cases" to "case", "CS" to "case", "ctn" to "case", "ea" to "each", "pcs" to "each", "Boxes" to "box",
        "box of 100" to "box", "rolls" to "roll", "pr." to "pair", "dz" to "dozen", "glass" to "glass",
    ) { unit, expected -> assertEquals(expected, Quantity.normalizeUnit(unit)) }
}
