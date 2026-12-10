package sitesync.intake

/**
 * The on-hand quantity a line adds, in the catalog item's unit, computed in code (SPEC 9.17): a port of
 * intake-service's quantity.ts, held to the same cases (contract/quantity-cases.json). The model only
 * copies the numbers as written. Anything this can't convert with certainty fails, and the line goes to
 * review: a wrong quantity made READY changes inventory unnoticed (9.16).
 */
sealed interface QuantityResult {
    data class Ok(val quantity: Long) : QuantityResult
    data class Failed(val reason: String) : QuantityResult
}

object Quantity {
    /** JavaScript's largest exact integer: intake-service can't hold a larger quantity, so neither may this. */
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    private val NUMBER_WORDS = mapOf(
        "one" to 1L, "two" to 2L, "three" to 3L, "four" to 4L, "five" to 5L, "six" to 6L, "seven" to 7L, "eight" to 8L,
        "nine" to 9L, "ten" to 10L, "eleven" to 11L, "twelve" to 12L, "thirteen" to 13L, "fourteen" to 14L,
        "fifteen" to 15L, "sixteen" to 16L, "seventeen" to 17L, "eighteen" to 18L, "nineteen" to 19L, "twenty" to 20L,
        "dozen" to 12L, "a dozen" to 12L,
    )

    private val UNIT_SYNONYMS = mapOf(
        "ea" to "each", "each" to "each", "pc" to "each", "pcs" to "each", "piece" to "each", "unit" to "each", "ct" to "each", "count" to "each",
        "cs" to "case", "case" to "case", "ctn" to "case", "carton" to "case",
        "bx" to "box", "box" to "box", "boxes" to "box",
        "pk" to "pack", "pkg" to "pack", "pack" to "pack", "package" to "pack",
        "rl" to "roll", "roll" to "roll",
        "pr" to "pair", "pair" to "pair",
        "dz" to "dozen", "doz" to "dozen", "dozen" to "dozen",
        "btl" to "bottle", "bottle" to "bottle",
    )

    private val DIGITS = Regex("""^\d{1,3}(,\d{3})+$|^\d+$""")
    private val NUMBERS = Regex("""\d[\d,]*(\.\d+)?""")
    private val DOZEN = Regex("""\bdozen\b""")
    private val OF_N = Regex("""\s+of\s+\d[\d,]*$""")
    private val CONTENTS = Regex("""\s+of\s+(\d[\d,]*)$""", RegexOption.IGNORE_CASE)
    private val PLURAL = Regex("""[^s]s$""")

    /** A whole number written as digits ("24", "1,000") or a small number word ("two", "a dozen"); otherwise null. */
    fun parseCount(text: String): Long? {
        val t = text.trim().lowercase()
        if (DIGITS.matches(t)) return t.replace(",", "").toLongOrNull()?.takeIf { it <= MAX_SAFE_INTEGER }
        return NUMBER_WORDS[t]
    }

    /**
     * How many items one pack holds, from phrasings like "12", "12ct", "case/12", "12 per case" or "dozen".
     * Null unless the text holds exactly one whole number (or says dozen): "4 x 6" is too ambiguous.
     */
    fun parsePackSize(text: String): Long? {
        val t = text.trim().lowercase()
        val numbers = NUMBERS.findAll(t).map { it.value }.toList()
        if (numbers.isEmpty()) return if (DOZEN.containsMatchIn(t)) 12 else null
        if (numbers.size != 1) return null
        val only = numbers[0]
        if ('.' in only) return null
        return parseCount(only)
    }

    /** A unit in one canonical form: lower case, singular, abbreviations expanded, any "of N" dropped. */
    fun normalizeUnit(unit: String): String {
        val u = unit.trim().lowercase().removeSuffix(".").replace(OF_N, "")
        val singular = if (u in UNIT_SYNONYMS || !PLURAL.containsMatchIn(u)) u else u.dropLast(1)
        return UNIT_SYNONYMS[singular] ?: singular
    }

    /** The N in a catalog unit like "box of 100", or null. */
    private fun contentsOf(unit: String): Long? = CONTENTS.find(unit.trim())?.groupValues?.get(1)?.let(::parseCount)

    /**
     * The quantity in the item's unit:
     * - the line's unit is the item's unit: the count;
     * - the line counts cases: count x units per case (the line's pack size, else the catalog's; they must agree);
     * - the line counts dozens of an item counted each: count x 12.
     * A pack size on the line that contradicts the catalog, or any other unit, fails.
     */
    fun compute(count: String, unit: String, packSize: String?, itemUnit: String, itemPackSize: Int?): QuantityResult {
        val n = parseCount(count) ?: return QuantityResult.Failed("count \"$count\" isn't a whole number")
        val linePack = packSize?.let { parsePackSize(it) ?: return QuantityResult.Failed("pack size \"$packSize\" doesn't parse") }

        val lineUnit = normalizeUnit(unit)
        val catalogUnit = normalizeUnit(itemUnit)
        val quantity: Long = when {
            lineUnit == catalogUnit -> {
                val contents = contentsOf(itemUnit)
                if (linePack != null && contents != null && linePack != contents) {
                    return QuantityResult.Failed("the line's $unit holds $linePack, the catalog's $itemUnit holds $contents")
                }
                n
            }
            lineUnit == "case" -> {
                if (linePack != null && itemPackSize != null && linePack != itemPackSize.toLong()) {
                    return QuantityResult.Failed("the line's case holds $linePack, the catalog's holds $itemPackSize")
                }
                val perCase = linePack ?: itemPackSize?.toLong() ?: return QuantityResult.Failed("no units per case on the line or in the catalog")
                Math.multiplyHigh(n, perCase).let { if (it != 0L) return QuantityResult.Failed("quantity is too large") }
                n * perCase
            }
            lineUnit == "dozen" && catalogUnit == "each" -> n * 12
            else -> return QuantityResult.Failed("can't convert \"$unit\" to \"$itemUnit\"")
        }
        if (quantity <= 0 || quantity > MAX_SAFE_INTEGER) return QuantityResult.Failed("quantity $quantity isn't above 0")
        return QuantityResult.Ok(quantity)
    }

    fun compute(line: ExtractedLine, item: Candidate): QuantityResult = compute(line.count, line.unit, line.packSize, item.unit, item.packSize)
}
