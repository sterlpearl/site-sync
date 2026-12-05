package sitesync.fleet

import io.micronaut.context.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.LoggerFactory
import sitesync.common.EventType
import sitesync.common.Sku
import sitesync.edge.ScanService
import sitesync.edge.SyncWorker
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The scale test's load generator (issue #10, docs/scale-test.md). Runs one edge-agent application
 * context per site in this JVM: the real scan service, SQLite outbox, sync worker and heartbeat,
 * with no HTTP server (scans go straight to [ScanService]). Prints and writes one sample a second.
 *
 * It doesn't cut anything itself: an outage is made from outside (Toxiproxy locally, a security
 * group or network ACL in AWS) while it runs.
 */
data class FleetOptions(
    /** Lines of `<siteId> <token>`, one per simulated site. */
    val tokensFile: File,
    val ingestUrl: String,
    val dataDir: File,
    /** Scans per second at each site. */
    val scanRate: Double,
    /** How long the sites scan. */
    val duration: Duration,
    /** After scanning stops, how long to wait for every outbox to empty. */
    val drainTimeout: Duration,
    val heartbeatInterval: Duration,
    /**
     * Share of scans that are COUNTED (0-100); the rest are split RECEIVED 5 : SOLD 4. Fewer counts
     * mean longer recomputes (ADR 0004), since each starts from the latest COUNTED.
     */
    val countedPercent: Int = 10,
    /** Start at most this many sites at once (startup is CPU-heavy). */
    val startParallelism: Int,
    val report: File,
    /**
     * One directory per site (`<dir>/<siteId>/site.crt`, `site.key`, `ca-root.crt`), from
     * docker/step-ca/enrol.sh. With it, each site presents its certificate to ingest-api (an
     * `https` ingest URL), as a real edge does (ADR 0013). Null: tokens only.
     */
    val identityDir: File? = null,
    val caUrl: String = "https://step-ca:9000",
)

/** One sample of the whole fleet. */
data class Sample(
    val at: Instant,
    val phase: String,
    val scanned: Long,
    val scanFailures: Long,
    val unsent: Long,
    val sitesBackingOff: Int,
    val sitesSyncedLast10s: Int,
) {
    fun csv() = listOf(at, at.epochSecond, phase, scanned, scanFailures, unsent, sitesBackingOff, sitesSyncedLast10s).joinToString(",")

    companion object {
        const val HEADER = "at,epoch,phase,scanned,scan_failures,unsent,sites_backing_off,sites_synced_last_10s"
    }
}

/** [roll] in 0..99: below [countedPercent] is COUNTED, the rest RECEIVED and SOLD 5 : 4. */
fun scanType(roll: Int, countedPercent: Int): EventType = when {
    roll < countedPercent -> EventType.COUNTED
    (roll - countedPercent) * 9 < (100 - countedPercent) * 5 -> EventType.RECEIVED
    else -> EventType.SOLD
}

/** Parses `<siteId> <token>` lines; blank lines and `#` comments are skipped. */
fun parseTokens(lines: List<String>): List<Pair<String, String>> =
    lines.map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.map { line ->
        val parts = line.split(Regex("\\s+"))
        require(parts.size == 2 && parts.all(String::isNotBlank)) { "expected '<siteId> <token>', got '$line'" }
        parts[0] to parts[1]
    }.also { sites ->
        require(sites.isNotEmpty()) { "no sites" }
        val dupes = sites.groupBy { it.first }.filterValues { it.size > 1 }.keys
        require(dupes.isEmpty()) { "duplicate site IDs: $dupes" }
    }

/** The properties that make an edge-agent context one site of the fleet. */
fun siteProperties(siteId: String, token: String, options: FleetOptions): Map<String, Any> = mapOf<String, Any>(
    "edge.site-id" to siteId,
    "edge.device-keys" to "fleet=unused", // no HTTP server, so no scanner ever presents it
    "edge.sync.token" to token,
    "edge.heartbeat.interval" to options.heartbeatInterval.toString(),
    "micronaut.http.services.ingest.url" to options.ingestUrl,
    "datasources.default.url" to
        "jdbc:sqlite:${File(options.dataDir, siteId).absolutePath}/edge.db?journal_mode=WAL&synchronous=FULL&busy_timeout=10000",
    // One event loop thread per site, not one per core: hundreds of sites share this JVM.
    "micronaut.netty.event-loops.default.num-threads" to 1,
    "otel.traces.exporter" to "none",
) + identityProperties(siteId, options)

private fun identityProperties(siteId: String, options: FleetOptions): Map<String, Any> {
    val dir = options.identityDir ?: return emptyMap()
    return mapOf(
        "edge.identity.enabled" to true,
        "edge.identity.dir" to File(dir, siteId).absolutePath,
        "edge.identity.ca-url" to options.caUrl,
        // A certificate lasts 24 hours, longer than any run, so nothing renews mid-run; and one
        // directory watcher per site would be hundreds of threads in this JVM.
        "micronaut.certificate.file.site.refresh-mode" to "NONE",
    )
}

class Site(val id: String, val context: ApplicationContext) {
    val scans: ScanService = context.getBean(ScanService::class.java)
    val sync: SyncWorker = context.getBean(SyncWorker::class.java)
}

class Fleet(private val options: FleetOptions) {
    private val log = LoggerFactory.getLogger(Fleet::class.java)
    private val scanned = AtomicLong()
    private val scanFailures = AtomicLong()

    fun run(): Boolean = runBlocking {
        val tokens = parseTokens(options.tokensFile.readLines())
        log.info("Starting {} sites against {}", tokens.size, options.ingestUrl)
        val sites = start(tokens)
        val report = options.report.printWriter()
        report.println(Sample.HEADER)
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val scanners = sites.map { site -> scope.launch { scanLoop(site) } }
            val scanUntil = Instant.now() + options.duration
            while (Instant.now() < scanUntil) {
                record(report, sample(sites, "scanning"))
                delay(1.seconds)
            }
            scanners.forEach { it.cancelAndJoin() }

            log.info("Scanning stopped; waiting up to {} for every outbox to empty", options.drainTimeout)
            val drainStart = Instant.now()
            val drainUntil = drainStart + options.drainTimeout
            while (true) {
                val sample = sample(sites, "draining")
                record(report, sample)
                if (sample.unsent == 0L) {
                    log.info("Drained in {}s; {} scans, {} failed", Duration.between(drainStart, Instant.now()).seconds, scanned.get(), scanFailures.get())
                    return@runBlocking true
                }
                if (Instant.now() > drainUntil) {
                    log.warn("Not drained after {}: {} events still unsent", options.drainTimeout, sample.unsent)
                    return@runBlocking false
                }
                delay(1.seconds)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } finally {
            report.close()
            sites.forEach { it.context.close() }
        }
    }

    private suspend fun start(tokens: List<Pair<String, String>>): List<Site> {
        val permits = Semaphore(options.startParallelism)
        return CoroutineScope(Dispatchers.IO).run {
            tokens.map { (id, token) ->
                async {
                    permits.withPermit {
                        File(options.dataDir, id).mkdirs()
                        Site(id, ApplicationContext.builder().properties(siteProperties(id, token, options)).start())
                    }
                }
            }.awaitAll()
        }.also { log.info("{} sites started", it.size) }
    }

    /** Scans at [FleetOptions.scanRate] with a little jitter, so sites don't scan in lockstep. */
    private suspend fun scanLoop(site: Site) {
        val random = Random(site.id.hashCode())
        val interval = (1000.0 / options.scanRate).milliseconds
        delay(random.nextLong(interval.inWholeMilliseconds.coerceAtLeast(1)).milliseconds)
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            val type = scanType(random.nextInt(100), options.countedPercent)
            try {
                site.scans.scan(Sku("SKU-${random.nextInt(50)}"), type, random.nextInt(0, 30), "fleet")
                scanned.incrementAndGet()
            } catch (e: Exception) {
                scanFailures.incrementAndGet()
                log.warn("{}: scan failed: {}", site.id, e.message)
            }
            delay(interval * (0.8 + random.nextDouble() * 0.4))
        }
    }

    private fun sample(sites: List<Site>, phase: String): Sample {
        val now = Instant.now()
        var unsent = 0L
        var backingOff = 0
        var synced = 0
        for (site in sites) {
            val status = site.sync.status()
            unsent += status.unsent
            if (status.currentBackoffMillis > 0) backingOff++
            if (status.lastSuccessfulSync?.isAfter(now.minusSeconds(10)) == true) synced++
        }
        return Sample(now, phase, scanned.get(), scanFailures.get(), unsent, backingOff, synced)
    }

    private fun record(report: java.io.PrintWriter, sample: Sample) {
        report.println(sample.csv())
        report.flush()
        log.info(
            "{} scanned={} failed={} unsent={} backingOff={} syncedLast10s={}",
            sample.phase, sample.scanned, sample.scanFailures, sample.unsent, sample.sitesBackingOff, sample.sitesSyncedLast10s,
        )
    }
}

private const val USAGE = """Usage: fleet --tokens <file> --ingest-url <url> [options]
  --tokens <file>          lines of '<siteId> <token>', one per simulated site (required)
  --ingest-url <url>       where the sites send (required)
  --data-dir <dir>         SQLite files, one directory per site (default ./fleet-data)
  --scan-rate <n>          scans per second at each site (default 1)
  --duration <seconds>     how long to scan (default 300)
  --drain-timeout <s>      how long to wait for the outboxes to empty afterwards (default 600)
  --heartbeat <seconds>    heartbeat interval (default 60)
  --counted-percent <n>    share of scans that are COUNTED, 0-100 (default 10)
  --start-parallelism <n>  sites started at once (default 8)
  --report <file>          one CSV row a second (default fleet-report.csv)
  --identity-dir <dir>     per-site certificates, <dir>/<siteId>/site.crt etc.; sites then present
                           them to an https --ingest-url (default: none, tokens only)
  --ca-url <url>           step-ca, for renewing a certificate that has expired (default https://step-ca:9000)"""

fun parseOptions(args: Array<String>): FleetOptions {
    val values = args.toList().chunked(2).associate { pair ->
        require(pair.size == 2 && pair[0].startsWith("--")) { "bad arguments near ${pair.joinToString(" ")}" }
        pair[0].removePrefix("--") to pair[1]
    }
    fun required(name: String) = requireNotNull(values[name]) { "--$name is required" }
    val unknown = values.keys - setOf("tokens", "ingest-url", "data-dir", "scan-rate", "duration", "drain-timeout", "heartbeat", "counted-percent", "start-parallelism", "report", "identity-dir", "ca-url")
    require(unknown.isEmpty()) { "unknown options: $unknown" }
    return FleetOptions(
        tokensFile = File(required("tokens")),
        ingestUrl = required("ingest-url"),
        dataDir = File(values["data-dir"] ?: "fleet-data"),
        scanRate = (values["scan-rate"] ?: "1").toDouble().also { require(it > 0) { "--scan-rate must be > 0" } },
        duration = Duration.ofSeconds((values["duration"] ?: "300").toLong()),
        drainTimeout = Duration.ofSeconds((values["drain-timeout"] ?: "600").toLong()),
        heartbeatInterval = Duration.ofSeconds((values["heartbeat"] ?: "60").toLong()),
        countedPercent = (values["counted-percent"] ?: "10").toInt().also { require(it in 0..100) { "--counted-percent must be 0-100" } },
        startParallelism = (values["start-parallelism"] ?: "8").toInt(),
        report = File(values["report"] ?: "fleet-report.csv"),
        identityDir = values["identity-dir"]?.let(::File),
        caUrl = values["ca-url"] ?: "https://step-ca:9000",
    )
}

fun main(args: Array<String>) {
    // Each site's sync and heartbeat block on Dispatchers.IO; the default cap of 64 threads would
    // make sites wait on each other, which a real fleet of separate machines never does.
    System.setProperty("kotlinx.coroutines.io.parallelism", "2048")
    // edge-agent's logback.xml is on the classpath too; this one keeps hundreds of sites quiet.
    System.setProperty("logback.configurationFile", "logback-fleet.xml")
    val options = try {
        parseOptions(args)
    } catch (e: IllegalArgumentException) {
        System.err.println("${e.message}\n\n$USAGE")
        exitProcess(2)
    }
    exitProcess(if (Fleet(options).run()) 0 else 1)
}
