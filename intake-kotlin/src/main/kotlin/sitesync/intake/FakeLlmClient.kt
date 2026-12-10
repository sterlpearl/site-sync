package sitesync.intake

import io.micronaut.core.type.Argument
import io.micronaut.json.JsonMapper
import kotlinx.coroutines.delay
import java.util.IdentityHashMap

/**
 * `intake.llm: fake`: answers from intake-service's fixture files (SPEC 6.8, 6.9), so tests and drills
 * need no API key. A fixture answers extract calls for documents containing `documentContains`, and
 * match calls for lines whose description is one of its `match` entries. Each list of answers is used
 * in order, one per call, and its last answer repeats.
 */
class FakeLlmClient(fixtures: List<Fixture>) : LlmClient {
    override val model = MODEL

    sealed interface Answer {
        data class Output(val output: Any?, val delayMs: Long? = null) : Answer
        data object Unavailable : Answer
    }

    data class Fixture(val documentContains: String, val extract: List<Answer>, val match: Map<String, List<Answer>> = emptyMap()) {
        init {
            require(documentContains.isNotEmpty() && extract.isNotEmpty() && match.values.all { it.isNotEmpty() }) { "a fixture needs answers" }
        }
    }

    private val fixtures = fixtures.toList()
    private val calls = IdentityHashMap<List<Answer>, Int>()

    override suspend fun extract(documentText: String): ModelCall {
        val fixture = fixtures.firstOrNull { documentText.contains(it.documentContains) }
            ?: throw LlmUnavailableException("fake model: no fixture for this document")
        return answer(fixture.extract)
    }

    override suspend fun match(line: ExtractedLine, candidates: List<Candidate>): ModelCall {
        val answers = fixtures.firstNotNullOfOrNull { it.match[line.description] }
            ?: throw LlmUnavailableException("fake model: no match fixture for \"${line.description}\"")
        return answer(answers)
    }

    private suspend fun answer(answers: List<Answer>): ModelCall {
        val n = synchronized(calls) { (calls[answers] ?: 0).also { calls[answers] = it + 1 } }
        return when (val answer = answers[minOf(n, answers.size - 1)]) {
            Answer.Unavailable -> throw LlmUnavailableException("fake model: unavailable")
            is Answer.Output -> {
                answer.delayMs?.let { delay(it) }
                ModelCall(answer.output, MODEL)
            }
        }
    }

    companion object {
        const val MODEL = "fake"
        private const val DIR = "/contract/fixtures/llm/"

        /** The fixture files intake-service's drills use, listed in the index the build writes. */
        fun fromClasspath(json: JsonMapper): FakeLlmClient {
            fun read(name: String) = requireNotNull(FakeLlmClient::class.java.getResourceAsStream(DIR + name)) { "fixture $name is missing" }.use { it.readBytes() }
            val names = read("index.txt").decodeToString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            return FakeLlmClient(names.map { parseFixture(requireNotNull(json.readValue(read(it), Argument.OBJECT_ARGUMENT)) { "fixture $it is empty" }) })
        }

        /** One fixture file's JSON, as plain values, checked the way intake-service's zod schema checks it. */
        fun parseFixture(value: Any): Fixture {
            val root = value as? Map<*, *> ?: error("a fixture is an object")
            val documentContains = root["documentContains"] as? String ?: error("documentContains: expected a string")
            val match = (root["match"] as? List<*>).orEmpty().associate { entry ->
                val m = entry as? Map<*, *> ?: error("match entries are objects")
                (m["description"] as? String ?: error("match.description: expected a string")) to answers(m["answers"])
            }
            return Fixture(documentContains, answers(root["extract"]), match)
        }

        private fun answers(value: Any?): List<Answer> = (value as? List<*> ?: error("answers: expected an array")).map { entry ->
            val a = entry as? Map<*, *> ?: error("an answer is an object")
            when {
                a["error"] == "unavailable" -> Answer.Unavailable
                a.containsKey("output") -> Answer.Output(a["output"], (a["delayMs"] as? Number)?.toLong())
                else -> error("an answer has an output or error: \"unavailable\"")
            }
        }
    }
}
