package sitesync.processor

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.event.StartupEvent
import io.micronaut.data.jdbc.runtime.JdbcOperations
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
import software.amazon.awssdk.services.sqs.SqsAsyncClient
import software.amazon.awssdk.services.sqs.model.QueueAttributeName
import java.time.Duration
import kotlin.time.toKotlinDuration

@ConfigurationProperties("alerts")
data class AlertConfig @ConfigurationInject constructor(
    val enabled: Boolean,
    val checkInterval: Duration,
    val offlineAfter: Duration,
    val gapFor: Duration,
)

enum class AlertKind { SITE_OFFLINE, SITE_GAP, DLQ_NOT_EMPTY }

/** A condition that holds right now. [siteId] is null for alerts that aren't about one site. */
data class AlertCondition(val kind: AlertKind, val siteId: String?, val detail: String)

/** What one check changed. */
data class AlertChange(val kind: AlertKind, val siteId: String?, val fired: Boolean, val detail: String)

/**
 * SPEC 6.5. Every [AlertConfig.checkInterval], works out which alert conditions hold and records
 * them in the `alert` table: pending until a condition has held for its wait, then fired (logged
 * at WARN), then resolved when it clears. The transaction takes an advisory lock, so with several
 * processors only one evaluates. With a webhook set, each fire and resolve also writes an
 * `alert_notification` row in the same transaction, for [AlertNotifier] to send.
 */
@Singleton
open class AlertMonitor(
    private val jdbc: JdbcOperations,
    private val sqs: SqsAsyncClient,
    private val config: AlertConfig,
    private val processor: ProcessorConfig,
    private val webhook: AlertWebhookConfig,
) {
    private val log = LoggerFactory.getLogger(AlertMonitor::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("alert-monitor"))

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (!config.enabled) {
            log.info("Alert monitor disabled")
            return
        }
        scope.launch {
            while (currentCoroutineContext().isActive) {
                try {
                    check()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Alert check failed, trying again in {}: {}", config.checkInterval, e.message)
                }
                delay(config.checkInterval.toKotlinDuration())
            }
        }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    /** One check. The DLQ is read before the transaction, so a slow SQS doesn't hold the lock. */
    fun check(): List<AlertChange> {
        val dlq = dlqCondition()
        return record(dlq)
    }

    /**
     * Null when SQS couldn't be read (the DLQ isn't judged this round); otherwise a list with zero
     * or one condition.
     */
    private fun dlqCondition(): List<AlertCondition>? = try {
        val url = sqs.getQueueUrl { it.queueName(processor.dlqName) }.join().queueUrl()
        val attributes = sqs.getQueueAttributes {
            it.queueUrl(url).attributeNames(
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES,
                QueueAttributeName.APPROXIMATE_NUMBER_OF_MESSAGES_NOT_VISIBLE,
            )
        }.join().attributes()
        val count = attributes.values.sumOf { it.toLong() }
        if (count > 0) listOf(AlertCondition(AlertKind.DLQ_NOT_EMPTY, null, "${processor.dlqName} holds $count messages")) else emptyList()
    } catch (e: Exception) {
        log.warn("Alert check couldn't read {}; leaving its alert as it was: {}", processor.dlqName, e.message)
        null
    }

    @Transactional
    open fun record(dlq: List<AlertCondition>?): List<AlertChange> {
        val locked = jdbc.prepareStatement("SELECT pg_try_advisory_xact_lock(?)") { st ->
            st.setLong(1, LOCK_KEY)
            st.executeQuery().use { rs -> rs.next(); rs.getBoolean(1) }
        }
        if (!locked) return emptyList() // another processor is checking right now

        val conditions = siteConditions() + dlq.orEmpty()
        val judged = buildSet {
            add(AlertKind.SITE_OFFLINE)
            add(AlertKind.SITE_GAP)
            if (dlq != null) add(AlertKind.DLQ_NOT_EMPTY)
        }
        val open = openAlerts()
        val changes = mutableListOf<AlertChange>()

        for (condition in conditions) {
            val existing = open[condition.kind to condition.siteId]
            val wait = waitFor(condition.kind)
            if (existing == null) {
                val id = insert(condition, firedNow = wait.isZero)
                if (wait.isZero) {
                    changes += AlertChange(condition.kind, condition.siteId, fired = true, condition.detail)
                    notify(id, NotificationEvent.FIRED)
                }
            } else if (existing.firedAt == null && fireIfHeld(existing.id, condition.detail, wait)) {
                changes += AlertChange(condition.kind, condition.siteId, fired = true, condition.detail)
                notify(existing.id, NotificationEvent.FIRED)
            }
        }

        val holding = conditions.map { it.kind to it.siteId }.toSet()
        for ((key, alert) in open) {
            if (key in holding || key.first !in judged) continue
            if (alert.firedAt == null) {
                delete(alert.id) // cleared before it ever fired
            } else {
                resolve(alert.id)
                changes += AlertChange(key.first, key.second, fired = false, alert.detail)
                notify(alert.id, NotificationEvent.RESOLVED)
            }
        }

        for (change in changes) {
            if (change.fired) log.warn("ALERT FIRING {} {}: {}", change.kind, change.siteId ?: "-", change.detail)
            else log.info("ALERT RESOLVED {} {}: {}", change.kind, change.siteId ?: "-", change.detail)
        }
        return changes
    }

    private fun waitFor(kind: AlertKind): Duration = when (kind) {
        AlertKind.SITE_GAP -> config.gapFor
        AlertKind.SITE_OFFLINE, AlertKind.DLQ_NOT_EMPTY -> Duration.ZERO
    }

    private fun siteConditions(): List<AlertCondition> {
        val offline = jdbc.prepareStatement(OFFLINE_SITES) { st ->
            st.setLong(1, config.offlineAfter.toMillis())
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val what = if (rs.getBoolean(3)) "last heartbeat" else "no heartbeat yet; last event"
                        add(AlertCondition(AlertKind.SITE_OFFLINE, rs.getString(1), "$what at ${rs.getTimestamp(2).toInstant()}"))
                    }
                }
            }
        }
        val gaps = jdbc.prepareStatement(GAP_SITES) { st ->
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(AlertCondition(AlertKind.SITE_GAP, rs.getString(1), "complete through siteSeq ${rs.getLong(2)}, but received up to ${rs.getLong(3)}"))
                    }
                }
            }
        }
        return offline + gaps
    }

    private data class OpenAlert(val id: Long, val detail: String, val firedAt: java.sql.Timestamp?)

    private fun openAlerts(): Map<Pair<AlertKind, String?>, OpenAlert> =
        jdbc.prepareStatement("SELECT id, kind, site_id, detail, fired_at FROM alert WHERE resolved_at IS NULL FOR UPDATE") { st ->
            st.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        put(AlertKind.valueOf(rs.getString(2)) to rs.getString(3), OpenAlert(rs.getLong(1), rs.getString(4), rs.getTimestamp(5)))
                    }
                }
            }
        }

    /** Returns the new alert's id. */
    private fun insert(condition: AlertCondition, firedNow: Boolean): Long =
        jdbc.prepareStatement(
            "INSERT INTO alert (kind, site_id, detail, condition_since, fired_at) VALUES (?, ?, ?, now(), CASE WHEN ? THEN now() END) RETURNING id",
        ) { st ->
            st.setString(1, condition.kind.name)
            st.setString(2, condition.siteId)
            st.setString(3, condition.detail)
            st.setBoolean(4, firedNow)
            st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }

    /** SPEC 6.5 notifications: only with a webhook URL set; otherwise nothing is written. */
    private fun notify(alertId: Long, event: NotificationEvent) {
        if (!webhook.enabled) return
        jdbc.prepareStatement("INSERT INTO alert_notification (alert_id, event) VALUES (?, ?) ON CONFLICT DO NOTHING") { st ->
            st.setLong(1, alertId)
            st.setString(2, event.name)
            st.executeUpdate()
        }
    }

    /** Fires a pending alert whose condition has held for [wait]. Returns true if it fired. */
    private fun fireIfHeld(id: Long, detail: String, wait: Duration): Boolean =
        jdbc.prepareStatement(
            "UPDATE alert SET fired_at = now(), detail = ? WHERE id = ? AND condition_since <= now() - ? * interval '1 millisecond'",
        ) { st ->
            st.setString(1, detail)
            st.setLong(2, id)
            st.setLong(3, wait.toMillis())
            st.executeUpdate()
        } == 1

    private fun resolve(id: Long) {
        jdbc.prepareStatement("UPDATE alert SET resolved_at = now() WHERE id = ?") { st -> st.setLong(1, id); st.executeUpdate() }
    }

    private fun delete(id: Long) {
        jdbc.prepareStatement("DELETE FROM alert WHERE id = ?") { st -> st.setLong(1, id); st.executeUpdate() }
    }

    private companion object {
        /** Any fixed number; only alert checks use it. */
        const val LOCK_KEY = 6_500_001L

        // Judged by the heartbeat when there is one, otherwise by the latest event (SPEC 6.5).
        const val OFFLINE_SITES = """
            SELECT site_id, COALESCE(last_heartbeat_at, last_event_at), last_heartbeat_at IS NOT NULL
            FROM site_sync_state
            WHERE COALESCE(last_heartbeat_at, last_event_at) < now() - ? * interval '1 millisecond'
        """

        const val GAP_SITES = "SELECT site_id, complete_through_seq, highest_seq_received FROM v_site_freshness WHERE gap > 0"
    }
}
