package sitesync.processor

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.event.StartupEvent
import io.micronaut.data.jdbc.runtime.JdbcOperations
import io.micronaut.json.JsonMapper
import io.micronaut.runtime.event.annotation.EventListener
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
import sitesync.common.Backoff
import sitesync.common.parseRetryAfter
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/** SPEC 6.5 notifications. A blank [url] turns them off: nothing is written or sent. */
@ConfigurationProperties("alerts.webhook")
data class AlertWebhookConfig @ConfigurationInject constructor(
    val url: String,
    val sendInterval: Duration,
    val minGap: Duration,
    val timeout: Duration,
    val retryBase: Duration,
    val retryCap: Duration,
    val giveUpAfter: Duration,
) {
    val enabled: Boolean get() = url.isNotBlank()

    /** Never print the URL: anyone holding it can post to the channel. */
    override fun toString() = "AlertWebhookConfig(url=${if (enabled) "<set>" else "<none>"}, sendInterval=$sendInterval)"
}

enum class NotificationEvent { FIRED, RESOLVED }

/** What one [AlertNotifier.sendDue] did. */
data class SendResult(val sent: Int, val failed: Int, val gaveUp: Int)

/**
 * SPEC 6.5 notifications, ADR 0025. Sends the `alert_notification` rows the alert check wrote to a
 * Microsoft Teams Workflows webhook, as Adaptive Cards. Rows are claimed with `FOR UPDATE SKIP
 * LOCKED`, so several processors never send the same row at once; failures retry with backoff.
 */
@Singleton
open class AlertNotifier(
    private val jdbc: JdbcOperations,
    private val json: JsonMapper,
    private val config: AlertWebhookConfig,
    private val alerts: AlertConfig,
) {
    private val log = LoggerFactory.getLogger(AlertNotifier::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("alert-notifier"))
    private val http = HttpClient.newBuilder().connectTimeout(config.timeout).build()
    private val backoff = Backoff(config.retryBase, config.retryCap)

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (!alerts.enabled || !config.enabled) {
            log.info("Alert notifications off ({})", if (!config.enabled) "no webhook URL" else "alerts disabled")
            return
        }
        log.info("Alert notifications on: Teams webhook")
        scope.launch {
            while (currentCoroutineContext().isActive) {
                try {
                    sendDue()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Alert notifier failed, trying again in {}: {}", config.sendInterval, e.javaClass.simpleName)
                }
                delay(config.sendInterval.toKotlinDuration())
            }
        }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    /** Sends everything due, a batch at a time, until a batch finds nothing it can send. */
    fun sendDue(): SendResult {
        var total = SendResult(0, 0, 0)
        while (true) {
            val batch = sendBatch()
            total = SendResult(total.sent + batch.sent, total.failed + batch.failed, total.gaveUp + batch.gaveUp)
            if (batch.sent + batch.gaveUp == 0) return total // nothing claimed, or only failures (they wait for backoff)
        }
    }

    /**
     * One transaction: claim up to [BATCH] due rows and send them in order. The row locks are held
     * while posting, so another processor skips them; a crash before the commit releases them unsent.
     */
    @Transactional
    open fun sendBatch(): SendResult {
        var sent = 0
        var failed = 0
        var gaveUp = 0
        for ((index, due) in claimDue().withIndex()) {
            if (due.createdAt.toInstant() < Instant.now() - config.giveUpAfter) {
                markGivenUp(due.id)
                log.error("Gave up on alert notification {} ({} {} {}) after {} attempts", due.id, due.event, due.kind, due.siteId ?: "-", due.attempts)
                gaveUp++
                continue
            }
            if (index > 0) Thread.sleep(config.minGap.toMillis()) // Teams throttles more than four a second
            val failure = post(card(due))
            if (failure == null) {
                markSent(due.id)
                sent++
            } else {
                val delay = backoff.delayAfterFailure(due.attempts + 1, failure.retryAfter)
                markFailed(due.id, failure.reason, delay)
                log.warn("Alert notification {} ({} {} {}) failed: {}; retrying in {}", due.id, due.event, due.kind, due.siteId ?: "-", failure.reason, delay)
                failed++
            }
        }
        return SendResult(sent, failed, gaveUp)
    }

    private data class Failure(val reason: String, val retryAfter: Duration?)

    /** Null on 2xx. The reason names the status or exception type, never the URL. */
    private fun post(body: String): Failure? = try {
        val request = HttpRequest.newBuilder(URI.create(config.url))
            .timeout(config.timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.discarding())
        if (response.statusCode() in 200..299) {
            null
        } else {
            val retryAfter = parseRetryAfter(response.headers().firstValue("Retry-After").orElse(null), Instant.now(), config.retryCap)
            Failure("HTTP ${response.statusCode()}", retryAfter)
        }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw e
    } catch (e: Exception) {
        Failure(e.javaClass.simpleName, null)
    }

    private data class Due(
        val id: Long,
        val event: NotificationEvent,
        val attempts: Int,
        val createdAt: Timestamp,
        val kind: String,
        val siteId: String?,
        val detail: String,
        val firedAt: Timestamp?,
        val resolvedAt: Timestamp?,
    )

    private fun claimDue(): List<Due> = jdbc.prepareStatement(CLAIM_DUE) { st ->
        st.setInt(1, BATCH)
        st.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        Due(
                            id = rs.getLong("id"),
                            event = NotificationEvent.valueOf(rs.getString("event")),
                            attempts = rs.getInt("attempts"),
                            createdAt = rs.getTimestamp("created_at"),
                            kind = rs.getString("kind"),
                            siteId = rs.getString("site_id"),
                            detail = rs.getString("detail"),
                            firedAt = rs.getTimestamp("fired_at"),
                            resolvedAt = rs.getTimestamp("resolved_at"),
                        ),
                    )
                }
            }
        }
    }

    private fun markSent(id: Long) = update("UPDATE alert_notification SET sent_at = now(), attempts = attempts + 1 WHERE id = ?", id)

    private fun markGivenUp(id: Long) = update("UPDATE alert_notification SET given_up_at = now() WHERE id = ?", id)

    private fun markFailed(id: Long, reason: String, delay: Duration) {
        jdbc.prepareStatement(
            "UPDATE alert_notification SET attempts = attempts + 1, last_error = ?, next_attempt_at = now() + ? * interval '1 millisecond' WHERE id = ?",
        ) { st ->
            st.setString(1, reason)
            st.setLong(2, delay.toMillis())
            st.setLong(3, id)
            st.executeUpdate()
        }
    }

    private fun update(sql: String, id: Long) {
        jdbc.prepareStatement(sql) { st -> st.setLong(1, id); st.executeUpdate() }
    }

    /** An Adaptive Card in the envelope Teams Workflows webhooks take (SPEC 6.5). */
    private fun card(due: Due): String {
        val firing = due.event == NotificationEvent.FIRED
        val title = "${if (firing) "FIRING" else "RESOLVED"} ${due.kind} ${due.siteId ?: "-"}"
        val facts = listOfNotNull(
            fact("Alert", due.kind),
            fact("Site", due.siteId ?: "-"),
            due.firedAt?.let { fact("Fired", it.toInstant().toString()) },
            due.resolvedAt?.takeIf { !firing }?.let { fact("Resolved", it.toInstant().toString()) },
        )
        val content = mapOf(
            "\$schema" to "http://adaptivecards.io/schemas/adaptive-card.json",
            "type" to "AdaptiveCard",
            "version" to "1.2",
            "body" to listOf(
                mapOf(
                    "type" to "TextBlock", "text" to title, "weight" to "Bolder", "size" to "Medium",
                    "color" to if (firing) "Attention" else "Good", "wrap" to true,
                ),
                mapOf("type" to "TextBlock", "text" to due.detail.take(MAX_DETAIL), "wrap" to true),
                mapOf("type" to "FactSet", "facts" to facts),
            ),
        )
        val message = mapOf(
            "type" to "message",
            "attachments" to listOf(
                mapOf("contentType" to "application/vnd.microsoft.card.adaptive", "contentUrl" to null, "content" to content),
            ),
        )
        return json.writeValueAsString(message)
    }

    private fun fact(title: String, value: String) = mapOf("title" to title, "value" to value)

    private companion object {
        const val BATCH = 10

        /** Teams' limit is 28 KB a message; this keeps the card far below it. */
        const val MAX_DETAIL = 1_000

        /**
         * Due rows, oldest first, skipping any whose alert has an earlier row not yet sent or given up
         * (so RESOLVED never goes before its FIRED), and any another processor holds.
         */
        const val CLAIM_DUE = """
            SELECT n.id, n.event, n.attempts, n.created_at, a.kind, a.site_id, a.detail, a.fired_at, a.resolved_at
            FROM alert_notification n
            JOIN alert a ON a.id = n.alert_id
            WHERE n.sent_at IS NULL AND n.given_up_at IS NULL AND n.next_attempt_at <= now()
              AND NOT EXISTS (
                SELECT 1 FROM alert_notification earlier
                WHERE earlier.alert_id = n.alert_id AND earlier.id < n.id
                  AND earlier.sent_at IS NULL AND earlier.given_up_at IS NULL
              )
            ORDER BY n.id
            LIMIT ?
            FOR UPDATE OF n SKIP LOCKED
        """
    }
}
