package sitesync.intake

import io.micronaut.context.event.StartupEvent
import io.micronaut.runtime.event.annotation.EventListener
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * At startup, embeds and stores every catalog SKU that's missing from the table or differs from the
 * seed (SPEC 6.9), so no separate seed step is needed. Its vectors come from this service's own
 * embedder and are never mixed with intake-service's.
 */
@Singleton
class CatalogSeeder(
    private val file: CatalogFile,
    private val store: CatalogStore,
    private val embedder: Embedder,
) {
    @EventListener
    fun onStartup(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        seed()
    }

    /** Returns how many SKUs it wrote. Running it again writes none. */
    fun seed(): Int {
        val stored = store.all().associateBy { it.sku }
        val changed = file.read().filter { stored[it.sku] != it }
        store.upsert(changed.zip(embedder.embed(changed.map { it.description })))
        if (changed.isNotEmpty()) log.info("Seeded {} catalog SKUs", changed.size)
        return changed.size
    }

    private companion object {
        val log = LoggerFactory.getLogger(CatalogSeeder::class.java)
    }
}
