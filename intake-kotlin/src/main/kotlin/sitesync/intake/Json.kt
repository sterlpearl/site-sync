package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper

/** JSON text as plain values (maps, lists, strings, numbers, booleans, null); text that isn't JSON comes back as is. */
fun JsonMapper.parseOutput(text: String): Any? =
    try {
        readValue(text, Argument.OBJECT_ARGUMENT)
    } catch (e: Exception) {
        text
    }

/** A string as JSON.stringify writes it, so messages built here match intake-service's byte for byte. */
fun jsonString(value: String): String = buildString {
    append('"')
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }
    append('"')
}

/** A number as JavaScript prints it: 0.9, 1 (not 1.0). Review reasons use it, as intake-service's do. */
fun jsNumber(value: Double): String =
    if (value == Math.rint(value) && !value.isInfinite() && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()
