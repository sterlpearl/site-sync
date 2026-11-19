package sitesync.processor

import io.micronaut.data.jdbc.runtime.JdbcOperations
import io.micronaut.transaction.annotation.Transactional
import jakarta.inject.Singleton
import sitesync.common.HeartbeatReceived
import sitesync.common.InventoryEvent
import java.sql.Timestamp

/**
 * Applies one event in one Postgres transaction (SPEC 6.3):
 *  1. insert it, ignoring an event_id we already have;
 *  2. if it was new, recompute inventory_level for its (site, sku);
 *  3. advance site_sync_state.complete_through_seq across every contiguous sequence number.
 *
 * Steps 2 and 3 lock the level row, then the sync-state row, before reading the events. A
 * concurrent transaction for the same (site, sku) or site waits, and its recompute then sees
 * this one's event. The lock order is always the same, so pollers can't deadlock.
 *
 * A different event reusing a (site_id, site_seq) violates the unique constraint and the
 * transaction fails. The message is left on the queue and dead-lettered.
 */
@Singleton
open class EventStore(private val jdbc: JdbcOperations) {

    /** Returns true if the event was new, false if it was a duplicate. */
    @Transactional
    open fun apply(event: InventoryEvent): Boolean {
        val site = event.siteId.value
        val sku = event.sku.value

        val inserted = jdbc.prepareStatement(INSERT_EVENT) { st ->
            st.setObject(1, event.eventId)
            st.setString(2, site)
            st.setLong(3, event.siteSeq)
            st.setString(4, sku)
            st.setString(5, event.type.name)
            st.setInt(6, event.quantity)
            st.setTimestamp(7, Timestamp.from(event.occurredAt))
            st.setString(8, event.deviceId)
            st.executeUpdate()
        } == 1

        if (inserted) recomputeLevel(site, sku)
        advanceSyncState(site, newEvent = inserted)
        return inserted
    }

    /**
     * Records a heartbeat (SPEC 6.3). Both columns only move forward, so a heartbeat that arrives
     * late, out of order, or twice changes nothing. Touches only the site's sync-state row.
     */
    @Transactional
    open fun apply(heartbeat: HeartbeatReceived) {
        jdbc.prepareStatement(UPSERT_HEARTBEAT) { st ->
            st.setString(1, heartbeat.heartbeat.siteId.value)
            st.setTimestamp(2, Timestamp.from(heartbeat.receivedAt))
            st.setLong(3, heartbeat.heartbeat.highestSiteSeq)
            st.executeUpdate()
        }
    }

    private fun recomputeLevel(site: String, sku: String) {
        update(LOCK_LEVEL_INSERT, site, sku)
        update(LOCK_LEVEL_SELECT, site, sku)
        update(RECOMPUTE_LEVEL, site, sku, site, sku, site, sku)
    }

    private fun advanceSyncState(site: String, newEvent: Boolean) {
        update(LOCK_SYNC_INSERT, site)
        val complete = jdbc.prepareStatement(LOCK_SYNC_SELECT) { st ->
            st.setString(1, site)
            st.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
        }
        jdbc.prepareStatement(ADVANCE_SYNC) { st ->
            st.setLong(1, complete)
            st.setString(2, site)
            st.setLong(3, complete)
            st.setLong(4, complete)
            st.setBoolean(5, newEvent)
            st.setString(6, site)
            st.executeUpdate()
        }
    }

    private fun update(sql: String, vararg params: String) {
        jdbc.prepareStatement(sql) { st ->
            params.forEachIndexed { i, p -> st.setString(i + 1, p) }
            st.execute()
        }
    }

    private companion object {
        const val INSERT_EVENT = """
            INSERT INTO inventory_event (event_id, site_id, site_seq, sku, type, quantity, occurred_at, device_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (event_id) DO NOTHING
        """

        // The placeholder row exists only so it can be locked; the recompute overwrites it in this transaction.
        const val LOCK_LEVEL_INSERT = """
            INSERT INTO inventory_level (site_id, sku, on_hand, as_of_seq, updated_at)
            VALUES (?, ?, 0, 0, now())
            ON CONFLICT (site_id, sku) DO NOTHING
        """
        const val LOCK_LEVEL_SELECT = "SELECT 1 FROM inventory_level WHERE site_id = ? AND sku = ? FOR UPDATE"

        // SPEC 6.4: start from the COUNTED event with the highest site_seq (or 0 if none), then add
        // RECEIVED and subtract SOLD for every later event. as_of_seq is the highest site_seq included.
        const val RECOMPUTE_LEVEL = """
            WITH last_count AS (
                SELECT site_seq, quantity FROM inventory_event
                WHERE site_id = ? AND sku = ? AND type = 'COUNTED'
                ORDER BY site_seq DESC
                LIMIT 1
            ),
            since AS (
                SELECT COALESCE((SELECT quantity FROM last_count), 0)
                         + COALESCE(SUM(CASE type WHEN 'RECEIVED' THEN quantity WHEN 'SOLD' THEN -quantity END), 0) AS on_hand,
                       GREATEST(COALESCE(MAX(site_seq), 0), COALESCE((SELECT site_seq FROM last_count), 0)) AS as_of_seq
                FROM inventory_event
                WHERE site_id = ? AND sku = ? AND site_seq > COALESCE((SELECT site_seq FROM last_count), 0)
            )
            UPDATE inventory_level
            SET on_hand = since.on_hand, as_of_seq = since.as_of_seq, updated_at = now()
            FROM since
            WHERE inventory_level.site_id = ? AND inventory_level.sku = ?
        """

        const val UPSERT_HEARTBEAT = """
            INSERT INTO site_sync_state (site_id, last_heartbeat_at, edge_highest_seq)
            VALUES (?, ?, ?)
            ON CONFLICT (site_id) DO UPDATE SET
                last_heartbeat_at = GREATEST(site_sync_state.last_heartbeat_at, EXCLUDED.last_heartbeat_at),
                edge_highest_seq  = GREATEST(site_sync_state.edge_highest_seq, EXCLUDED.edge_highest_seq)
        """

        const val LOCK_SYNC_INSERT = "INSERT INTO site_sync_state (site_id) VALUES (?) ON CONFLICT (site_id) DO NOTHING"
        const val LOCK_SYNC_SELECT = "SELECT complete_through_seq FROM site_sync_state WHERE site_id = ? FOR UPDATE"

        // The sequence numbers after `complete`, in order. While they're contiguous, site_seq - row_number
        // stays equal to `complete`; the highest such site_seq is the new complete_through_seq.
        const val ADVANCE_SYNC = """
            UPDATE site_sync_state
            SET complete_through_seq = (
                    SELECT COALESCE(MAX(site_seq), ?)
                    FROM (
                        SELECT site_seq, site_seq - ROW_NUMBER() OVER (ORDER BY site_seq) AS offset_from_start
                        FROM inventory_event
                        WHERE site_id = ? AND site_seq > ?
                    ) after_complete
                    WHERE offset_from_start = ?
                ),
                last_event_at = CASE WHEN ? THEN now() ELSE last_event_at END
            WHERE site_id = ?
        """
    }
}
