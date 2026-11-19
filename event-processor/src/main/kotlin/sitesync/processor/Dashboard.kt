package sitesync.processor

import com.fasterxml.jackson.annotation.JsonInclude
import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.core.io.ResourceResolver
import io.micronaut.data.jdbc.runtime.JdbcOperations
import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.serde.annotation.Serdeable
import io.micronaut.transaction.annotation.Transactional
import jakarta.inject.Singleton
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant

@ConfigurationProperties("dashboard")
data class DashboardConfig @ConfigurationInject constructor(val maxSkus: Int)

/** SPEC 6.6: the first that applies, in this order. */
enum class SiteStatus { OFFLINE, GAP, BACKLOG, IDLE, OK }

// Serde leaves out nulls and empty lists by default; the page expects every field.
@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class SiteView(
    val siteId: String,
    val status: SiteStatus,
    val completeThroughSeq: Long,
    val highestSeqReceived: Long,
    val gap: Long,
    val notYetReceived: Long,
    val edgeHighestSeq: Long?,
    val lastEventAt: Instant?,
    val lastHeartbeatAt: Instant?,
    val lastSeenAt: Instant?,
)

@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class AlertView(val kind: String, val siteId: String?, val detail: String, val conditionSince: Instant, val firedAt: Instant)

@Serdeable
data class SkuOnHand(val sku: String, val onHand: Long)

@Serdeable
@JsonInclude(JsonInclude.Include.ALWAYS)
data class Dashboard(
    val generatedAt: Instant,
    val sites: List<SiteView>,
    val alerts: List<AlertView>,
    val onHand: List<SkuOnHand>,
    val onHandTruncated: Boolean,
)

/**
 * A site's status (SPEC 6.6). [offlineAfter] is `alerts.offline-after`, so `OFFLINE` here means
 * the same as a `SITE_OFFLINE` alert. A site is last heard from at its latest heartbeat, or at its
 * latest event if it has never sent one.
 */
fun siteStatus(
    now: Instant,
    offlineAfter: Duration,
    lastEventAt: Instant?,
    lastHeartbeatAt: Instant?,
    gap: Long,
    notYetReceived: Long,
): SiteStatus {
    val lastSeen = lastHeartbeatAt ?: lastEventAt
    val recent = { at: Instant? -> at != null && !at.isBefore(now - offlineAfter) }
    return when {
        !recent(lastSeen) -> SiteStatus.OFFLINE
        gap > 0 -> SiteStatus.GAP
        notYetReceived > 0 -> SiteStatus.BACKLOG
        !recent(lastEventAt) -> SiteStatus.IDLE
        else -> SiteStatus.OK
    }
}

/** Reads the reporting views for the dashboard, in one read-only transaction so they agree. */
@Singleton
open class DashboardReader(
    private val jdbc: JdbcOperations,
    private val alerts: AlertConfig,
    private val config: DashboardConfig,
) {
    @Transactional(readOnly = true)
    open fun read(): Dashboard {
        // The database's clock, the one last_event_at and the alert checks use.
        val now = jdbc.prepareStatement("SELECT now()") { st ->
            st.executeQuery().use { rs -> rs.next(); rs.getTimestamp(1).toInstant() }
        }
        val sites = jdbc.prepareStatement(SITES) { st ->
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val lastEventAt = rs.instant("last_event_at")
                        val lastHeartbeatAt = rs.instant("last_heartbeat_at")
                        val gap = rs.getLong("gap")
                        val notYetReceived = rs.getLong("not_yet_received")
                        add(
                            SiteView(
                                siteId = rs.getString("site_id"),
                                status = siteStatus(now, alerts.offlineAfter, lastEventAt, lastHeartbeatAt, gap, notYetReceived),
                                completeThroughSeq = rs.getLong("complete_through_seq"),
                                highestSeqReceived = rs.getLong("highest_seq_received"),
                                gap = gap,
                                notYetReceived = notYetReceived,
                                edgeHighestSeq = rs.getLong("edge_highest_seq").takeUnless { rs.wasNull() },
                                lastEventAt = lastEventAt,
                                lastHeartbeatAt = lastHeartbeatAt,
                                lastSeenAt = lastHeartbeatAt ?: lastEventAt,
                            ),
                        )
                    }
                }
            }
        }
        val active = jdbc.prepareStatement(ALERTS) { st ->
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(AlertView(rs.getString(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), rs.getTimestamp(5).toInstant()))
                    }
                }
            }
        }
        // One row more than the limit tells us whether there were more.
        val skus = jdbc.prepareStatement(ON_HAND) { st ->
            st.setInt(1, config.maxSkus + 1)
            st.executeQuery().use { rs ->
                buildList { while (rs.next()) add(SkuOnHand(rs.getString(1), rs.getLong(2))) }
            }
        }
        return Dashboard(now, sites, active, skus.take(config.maxSkus), skus.size > config.maxSkus)
    }

    private fun ResultSet.instant(column: String): Instant? = getTimestamp(column)?.toInstant()

    private companion object {
        const val SITES = """
            SELECT site_id, complete_through_seq, highest_seq_received, gap, last_event_at,
                   last_heartbeat_at, edge_highest_seq, not_yet_received
            FROM v_site_freshness ORDER BY site_id
        """
        const val ALERTS = "SELECT kind, site_id, detail, condition_since, fired_at FROM v_active_alerts ORDER BY fired_at, kind, site_id"
        const val ON_HAND = "SELECT sku, on_hand FROM v_on_hand_by_sku ORDER BY sku LIMIT ?"
    }
}

/** SPEC 6.6: the JSON, and the page at /dashboard (and /dashboard/, which Micronaut routes the same). */
@Controller
class DashboardController(private val reader: DashboardReader, resources: ResourceResolver) {

    private val page: String = resources.getResourceAsStream("classpath:dashboard/index.html")
        .orElseThrow { IllegalStateException("dashboard/index.html is missing from the classpath") }
        .use { it.readAllBytes().decodeToString() }

    @Get("/api/dashboard")
    fun dashboard(): Dashboard = reader.read()

    @Get("/dashboard", produces = [MediaType.TEXT_HTML])
    fun page(): String = page
}
