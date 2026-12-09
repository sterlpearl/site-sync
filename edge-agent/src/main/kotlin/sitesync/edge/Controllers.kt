package sitesync.edge

import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.RequestAttribute
import io.micronaut.http.exceptions.HttpStatusException
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.serde.annotation.Serdeable
import sitesync.common.EventType
import sitesync.common.InventoryEvent
import sitesync.common.Sku
import java.time.Instant

// HTTP DTOs use a plain String sku. With a value-class constructor parameter, Kotlin makes the
// JVM constructor private and Micronaut's generated introspection can't call it.
@Serdeable
data class ScanRequest(val sku: String, val type: EventType, val quantity: Int)

@Serdeable
data class OnHand(val sku: String, val onHand: Int, val updatedAt: Instant)

private fun LocalInventory.toOnHand() = OnHand(sku, onHand, updatedAt)

/**
 * Local scan API. [DeviceAuthFilter] has already checked the device key and set [DEVICE_ID].
 *
 * Every controller that touches SQLite runs on [TaskExecutors.IO] (platform threads), not BLOCKING (virtual threads):
 * the driver waits for the write lock in native code, which pins the carrier, so the scan holding the lock could be
 * left with no carrier and every scan stalled until the busy timeout (SPEC 6.1, ADR 0021).
 */
@Controller("/scans")
@ExecuteOn(TaskExecutors.IO)
class ScanController(private val scans: ScanService) {

    @Post
    fun scan(@Body request: ScanRequest, @RequestAttribute(DEVICE_ID) deviceId: String): InventoryEvent {
        // Same rule ingest-api enforces, so the outbox never holds an event the cloud will refuse.
        if (request.quantity < 0) throw HttpStatusException(HttpStatus.BAD_REQUEST, "quantity must be >= 0")
        return scans.scan(Sku(request.sku), request.type, request.quantity, deviceId)
    }
}

/** Local on-hand. Reads only the local SQLite store, so it works offline. */
@Controller("/inventory")
@ExecuteOn(TaskExecutors.IO)
class InventoryController(private val inventory: LocalInventoryRepository) {

    @Get
    fun all(): List<OnHand> = inventory.findAllOrderBySku().map { it.toOnHand() }

    /** 404 for a SKU never scanned at this site. */
    @Get("/{sku}")
    fun one(sku: String): OnHand? = inventory.findBySku(sku)?.toOnHand()
}
