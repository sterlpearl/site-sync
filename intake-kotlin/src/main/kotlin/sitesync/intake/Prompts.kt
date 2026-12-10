package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import jakarta.inject.Singleton

/**
 * The prompts and output schemas intake-service owns and this service shares (SPEC 6.9): one text and
 * one schema per version, from `intake-service/prompts/`, copied onto the classpath by the build.
 */
@Singleton
class Prompts(json: JsonMapper) {
    val extractSystem: String = text(EXTRACT_VERSION)
    val matchSystem: String = text(MATCH_VERSION)

    /** The structured-output schemas, sent exactly as committed. */
    val extractSchema: Map<String, Any?> = schema(json, EXTRACT_VERSION)
    val matchSchema: Map<String, Any?> = schema(json, MATCH_VERSION)

    companion object {
        const val EXTRACT_VERSION = "extract-v2"
        const val MATCH_VERSION = "match-v1"

        /** Stored with each document (SPEC 6.8): both prompts that produced its result. */
        const val VERSION = "$EXTRACT_VERSION+$MATCH_VERSION"

        private fun resource(name: String): ByteArray =
            requireNotNull(Prompts::class.java.getResourceAsStream("/contract/prompts/$name")) { "prompt file $name is missing" }.use { it.readBytes() }

        /** A prompt's text, without the file's final newline. */
        private fun text(version: String): String = resource("$version.txt").decodeToString().trimEnd()

        private fun schema(json: JsonMapper, version: String): Map<String, Any?> =
            requireNotNull(json.readValue(resource("$version.schema.json"), Argument.mapOf(String::class.java, Any::class.java))) { "$version.schema.json is empty" }

        /** The extract call's user message (prompts/README.md). */
        fun extractMessage(documentText: String): String = "<document>\n$documentText\n</document>"

        /** The match call's user message: the line and its candidates as one line of JSON, keys in the README's order. */
        fun matchMessage(line: ExtractedLine, candidates: List<Candidate>): String {
            fun str(value: String?) = value?.let(::jsonString) ?: "null"
            val lineJson = """{"rawText":${str(line.rawText)},"description":${str(line.description)},"unit":${str(line.unit)},"packSize":${str(line.packSize)}}"""
            val candidateJson = candidates.joinToString(",", "[", "]") {
                """{"sku":${str(it.sku)},"description":${str(it.description)},"unit":${str(it.unit)},"unitsPerCase":${it.packSize ?: "null"}}"""
            }
            return """{"line":$lineJson,"candidates":$candidateJson}"""
        }
    }
}
