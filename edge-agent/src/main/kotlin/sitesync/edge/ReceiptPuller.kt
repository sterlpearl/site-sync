package sitesync.edge

import sitesync.common.parseRetryAfter
import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.annotation.Property
import io.micronaut.context.event.StartupEvent
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.runtime.event.annotation.EventListener
import io.micronaut.serde.annotation.Serdeable
import io.micronaut.transaction.annotation.Transactional
import jakarta.annotation.PreDestroy
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import sitesync.common.EventType
import sitesync.common.Sku
import java.time.Clock
import java.time.Duration
import java.util.UUID
import kotlin.time.toKotlinDuration

/** The device recorded on scans that came from intake receipts. No scanner may use this name (SPEC 6.1). */
const val INTAKE_DEVICE = "intake"

@ConfigurationProperties("edge.receipts")
data class ReceiptsConfig @ConfigurationInject constructor(
    val enabled: Boolean,
    val interval: Duration,
)

/** One READY receipt from intake-service, through ingest-api (SPEC 6.2, 6.8). */
@Serdeable
data class Receipt(val receiptId: UUID, val sku: String, val quantity: Int)

@Serdeable
data class ReceiptPage(val receipts: List<Receipt>)

@Singleton
open class ReceiptApplier(
    private val scans: ScanService,
    private val applied: AppliedReceiptRepository,
    private val clock: Clock,
) {
    /**
     * Applies [receipt] as a RECEIVED scan by `intake`, in one transaction with its `applied_receipt`
     * row, so it's as durable as a scan and never applied twice. Returns false if it already was.
     */
    @Transactional
    open fun apply(receipt: Receipt): Boolean {
        if (applied.existsById(receipt.receiptId)) return false
        val event = scans.scan(Sku(receipt.sku), EventType.RECEIVED, receipt.quantity, INTAKE_DEVICE)
        applied.save(AppliedReceipt(receipt.receiptId, event.eventId, clock.instant()))
        return true
    }
}

/**
 * Pulls this site's READY receipts from intake-service through ingest-api, applies each as a
 * RECEIVED scan, then acks it (SPEC 6.1). A lost ack only means the receipt comes back and is
 * skipped. It runs on its own, so scanning and the outbox never depend on it.
 */
@Singleton
class ReceiptPuller(
    @param:Client(id = "ingest") private val http: HttpClient,
    private val applier: ReceiptApplier,
    private val config: ReceiptsConfig,
    private val sync: SyncConfig,
    @Property(name = "edge.site-id") siteId: String,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(ReceiptPuller::class.java)
    private val path = "/v1/sites/$siteId/receipts"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("receipt-puller"))

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (!config.enabled) {
            log.info("Receipt puller disabled")
            return
        }
        scope.launch { run() }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    private suspend fun run() {
        delay(randomDelayUpTo(sync.startupDelayMax).toKotlinDuration())
        var failing = false
        while (currentCoroutineContext().isActive) {
            var wait = config.interval
            try {
                val applied = pullOnce()
                if (applied > 0) log.info("Applied {} receipts from intake", applied)
                if (failing) log.info("Receipt pulls recovered")
                failing = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!failing) log.warn("Pulling receipts failed, will keep trying every {}: {}", config.interval, e.message)
                failing = true
                // Wait at least as long as the cloud asked, as the sync worker does.
                retryAfterOf(e)?.let { if (it > wait) wait = it }
            }
            delay(wait.toKotlinDuration())
        }
    }

    /** One pull: applies every receipt returned and acks each. Returns how many were newly applied; throws on failure. */
    internal fun pullOnce(): Int {
        val page = http.toBlocking().retrieve(HttpRequest.GET<Any>(path), ReceiptPage::class.java)
        var applied = 0
        for (receipt in page.receipts) {
            if (applier.apply(receipt)) applied++
            val ack = http.toBlocking().exchange(HttpRequest.POST("$path/${receipt.receiptId}:ack", ""), String::class.java)
            if (ack.status != HttpStatus.NO_CONTENT) throw SyncFailedException("ack answered ${ack.status.code}, expected 204")
        }
        return applied
    }

    private fun retryAfterOf(e: Exception): Duration? {
        if (e !is HttpClientResponseException) return null
        if (e.status != HttpStatus.SERVICE_UNAVAILABLE && e.status != HttpStatus.TOO_MANY_REQUESTS) return null
        return parseRetryAfter(e.response.headers.get(HttpHeaders.RETRY_AFTER), clock.instant(), sync.retryAfterMax)
    }
}
