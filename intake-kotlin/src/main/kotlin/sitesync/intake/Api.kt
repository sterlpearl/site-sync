package sitesync.intake

import io.micronaut.context.annotation.Value
import io.micronaut.core.type.Argument
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Header
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.QueryValue
import io.micronaut.http.annotation.RequestFilter
import io.micronaut.http.annotation.ServerFilter
import io.micronaut.json.JsonMapper
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import jakarta.inject.Singleton
import kotlinx.coroutines.runBlocking
import java.util.UUID

/** intake's settings (SPEC 6.8), with its defaults. */
@Singleton
class IntakeConfig(
    @Value("\${intake.sites}") sites: String,
    @Value("\${intake.auto-accept-threshold}") threshold: String,
    @Value("\${intake.operator-port}") val operatorPort: Int,
    @Value("\${intake.site-port}") val sitePort: Int,
) {
    val sites: List<String> = sites.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * A line is READY automatically only at or above this confidence (SPEC 6.8, 9.16). An empty value
     * (compose passes one when .env doesn't set it) means the default, never 0.
     */
    val threshold: Double = threshold.trim().ifEmpty { null }?.toDouble() ?: DEFAULT_THRESHOLD

    init {
        require(this.sites.isNotEmpty()) { "intake.sites must name at least one site" }
        require(this.threshold in 0.0..1.0) { "intake.auto-accept-threshold must be from 0 to 1, not ${this.threshold}" }
    }

    companion object {
        const val DEFAULT_THRESHOLD = 0.9
    }
}

@Serdeable
data class ErrorBody(val error: String)

@Serdeable
data class Health(val status: String)

@Serdeable
data class ReviewQueue(val lines: List<ReviewItem>)

@Serdeable
data class Receipts(val receipts: List<Receipt>)

private fun error(status: HttpStatus, message: String): HttpResponse<ErrorBody> = HttpResponse.status<ErrorBody>(status).body(ErrorBody(message))
private fun badRequest(message: String) = error(HttpStatus.BAD_REQUEST, message)
private fun notFound(what: String) = error(HttpStatus.NOT_FOUND, "$what not found")

/**
 * Both APIs are served by one server on two ports (SPEC 6.9). An operator route on the site port, or a
 * site route on the operator port, is answered 404, as if that listener didn't have it.
 */
@ServerFilter("/v1/**", "/internal/**")
class PortFilter(private val config: IntakeConfig) {
    @RequestFilter
    fun onlyOnItsPort(request: HttpRequest<*>): HttpResponse<*>? {
        val expected = if (request.path.startsWith("/internal/")) config.sitePort else config.operatorPort
        return if (request.serverAddress.port == expected) null else notFound("route")
    }
}

/** `/health` on both ports, as intake-service answers it. */
@Controller
class HealthController {
    @Get("/health")
    fun health() = Health("UP")
}

/** The operator API (SPEC 6.8, port 3000): submit documents and review lines. No auth; compose publishes it on 127.0.0.1 only. */
@Controller("/v1")
@ExecuteOn(TaskExecutors.BLOCKING)
class OperatorController(
    private val intake: Intake,
    private val store: DocumentStore,
    private val llm: LlmClient,
    private val config: IntakeConfig,
    private val json: JsonMapper,
) {
    @Post("/sites/{siteId}/documents")
    fun submit(@PathVariable siteId: String, @Body body: String?): HttpResponse<*> {
        if (siteId !in config.sites) return notFound("site $siteId")
        val text = when (val parsed = documentText(body)) {
            is Parsed.Ok -> parsed.value
            is Parsed.Bad -> return badRequest(parsed.message)
        }
        // The same document for the same site returns the first result and creates nothing (SPEC 6.8).
        val documentId = documentIdOf(siteId, text)
        store.find(documentId)?.let { return HttpResponse.ok(it) }

        val recorder = UsageRecorder(llm)
        val processed = runBlocking { intake.process(recorder, text, config.threshold, ModelBudget()) }
        val model = processed.models.joinToString(", ").ifEmpty { llm.model }
        val stored = store.save(documentId, siteId, text, model, config.threshold, recorder.usage(), processed)
        return HttpResponse.created(stored)
    }

    @Get("/documents/{documentId}")
    fun document(@PathVariable documentId: String): HttpResponse<*> =
        store.find(documentId)?.let { HttpResponse.ok(it) } ?: notFound("document $documentId")

    @Get("/review")
    fun review(@QueryValue siteId: String?): HttpResponse<*> {
        if (siteId != null) {
            if (siteId.isEmpty()) return badRequest("siteId: must not be empty")
            if (siteId !in config.sites) return notFound("site $siteId")
        }
        return HttpResponse.ok(ReviewQueue(store.reviewQueue(siteId)))
    }

    @Post("/review/{documentId}/{lineNo}")
    fun decide(@PathVariable documentId: String, @PathVariable lineNo: String, @Body body: String?): HttpResponse<*> {
        val n = lineNo.toIntOrNull()?.takeIf { it > 0 } ?: return notFound("line")
        val action = when (val parsed = reviewAction(body)) {
            is Parsed.Ok -> parsed.value
            is Parsed.Bad -> return badRequest(parsed.message)
        }
        return when (val result = store.decide(documentId, n, action)) {
            is ReviewResult.Decided -> HttpResponse.ok(result.line)
            ReviewResult.NotFound -> notFound("line $documentId/$n")
            is ReviewResult.Conflict -> error(HttpStatus.CONFLICT, "the line was already decided: ${result.decision}")
            is ReviewResult.Invalid -> badRequest(result.message)
        }
    }

    private sealed interface Parsed<out T> {
        data class Ok<T>(val value: T) : Parsed<T>
        data class Bad(val message: String) : Parsed<Nothing>
    }

    private fun jsonObject(body: String?): Map<*, *>? =
        body?.let { runCatching { json.readValue(it, Argument.OBJECT_ARGUMENT) }.getOrNull() } as? Map<*, *>

    /** `{ text }` and nothing else; the text trimmed, not empty, and at most 1 MB, which only stops runaway requests. */
    private fun documentText(body: String?): Parsed<String> {
        val root = jsonObject(body) ?: return Parsed.Bad("expected a JSON object")
        (root.keys - "text").firstOrNull()?.let { return Parsed.Bad("unrecognized key: $it") }
        val text = (root["text"] as? String ?: return Parsed.Bad("text: expected a string")).trim()
        if (text.isEmpty()) return Parsed.Bad("text: must not be empty")
        if (text.length > MAX_TEXT) return Parsed.Bad("text: at most $MAX_TEXT characters")
        return Parsed.Ok(text)
    }

    /** `{ action: ACCEPT | REJECT }` or `{ action: CORRECT, sku, quantity }`, with no other keys. */
    private fun reviewAction(body: String?): Parsed<ReviewAction> {
        val root = jsonObject(body) ?: return Parsed.Bad("expected a JSON object")
        val allowed = if (root["action"] == "CORRECT") setOf("action", "sku", "quantity") else setOf("action")
        (root.keys - allowed).firstOrNull()?.let { return Parsed.Bad("unrecognized key: $it") }
        return when (root["action"]) {
            "ACCEPT" -> Parsed.Ok(ReviewAction.Accept)
            "REJECT" -> Parsed.Ok(ReviewAction.Reject)
            "CORRECT" -> {
                val sku = (root["sku"] as? String)?.takeIf { it.isNotEmpty() } ?: return Parsed.Bad("sku: expected a non-empty string")
                // The line table's quantity is an integer column.
                val quantity = wholeNumber(root["quantity"])?.takeIf { it in 1..Int.MAX_VALUE.toLong() }
                    ?: return Parsed.Bad("quantity: expected a whole number from 1 to ${Int.MAX_VALUE}")
                Parsed.Ok(ReviewAction.Correct(sku, quantity))
            }
            else -> Parsed.Bad("action: expected ACCEPT, CORRECT or REJECT")
        }
    }

    private fun wholeNumber(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Double -> value.takeIf { it == Math.rint(it) && it in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble() }?.toLong()
        else -> null
    }

    private companion object {
        const val MAX_TEXT = 1_000_000
    }
}

/**
 * The site API (SPEC 6.8, port 3001). Only ingest-api can reach it, and it sets `X-Site-Id` to the
 * site it authenticated (9.15), so a request for any other site is refused.
 */
@Controller("/internal/sites/{siteId}/receipts")
@ExecuteOn(TaskExecutors.BLOCKING)
class SiteController(private val store: DocumentStore) {

    @Get
    fun receipts(@PathVariable siteId: String, @Header("X-Site-Id") asSite: String?, @QueryValue limit: String?): HttpResponse<*> {
        if (asSite != siteId) return forbidden(siteId)
        val n = if (limit == null) DocumentStore.MAX_RECEIPTS else {
            limit.toDoubleOrNull()?.takeIf { it == Math.rint(it) && it >= 1 }?.let { minOf(it, Int.MAX_VALUE.toDouble()).toInt() }
                ?: return badRequest("limit: expected a whole number above 0")
        }
        return HttpResponse.ok(Receipts(store.readyReceipts(siteId, n)))
    }

    @Post("/{receiptId}:ack")
    fun ack(@PathVariable siteId: String, @PathVariable receiptId: String, @Header("X-Site-Id") asSite: String?): HttpResponse<*> {
        if (asSite != siteId) return forbidden(siteId)
        val id = runCatching { UUID.fromString(receiptId) }.getOrNull()?.takeIf { it.toString() == receiptId.lowercase() }
            ?: return notFound("receipt")
        return if (store.ack(siteId, id)) HttpResponse.noContent<Any>() else notFound("receipt $receiptId")
    }

    private fun forbidden(siteId: String) = error(HttpStatus.FORBIDDEN, "not authorized for site $siteId")
}
