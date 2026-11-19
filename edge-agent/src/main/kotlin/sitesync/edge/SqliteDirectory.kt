package sitesync.edge

import io.micronaut.configuration.jdbc.hikari.DatasourceConfiguration
import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.context.event.BeanCreatedEventListener
import jakarta.inject.Singleton
import java.nio.file.Files
import java.nio.file.Path

/**
 * SQLite creates the database file but not its directory. This creates the directory first,
 * before the connection pool opens, so a fresh `EDGE_DATA_DIR` works.
 */
@Singleton
class SqliteDirectoryCreator : BeanCreatedEventListener<DatasourceConfiguration> {
    override fun onCreated(event: BeanCreatedEvent<DatasourceConfiguration>): DatasourceConfiguration {
        event.bean.url?.let(::sqliteFile)?.parent?.let { Files.createDirectories(it) }
        return event.bean
    }
}

/** The file path in a `jdbc:sqlite:` URL, or null for other databases and in-memory SQLite. */
fun sqliteFile(url: String): Path? {
    val path = url.removePrefix("jdbc:sqlite:").takeIf { it != url } ?: return null
    val file = path.removePrefix("file:").substringBefore('?')
    return if (file.isEmpty() || file == ":memory:") null else Path.of(file)
}
