package sitesync.ingest

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.annotation.Requires
import io.micronaut.json.JsonMapper
import io.micronaut.scheduling.annotation.Scheduled
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory
import sitesync.common.identity.CertificateRenewer
import sitesync.common.identity.IdentityFiles
import sitesync.common.identity.Pem
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509CRL
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** HTTPS with client certificates (ADR 0013 step 2, SPEC 6.2). */
@ConfigurationProperties("ingest.tls")
data class TlsConfig @ConfigurationInject constructor(
    val enabled: Boolean,
    /** ingest-api's own identity: site.crt (server certificate + intermediate), site.key, ca-root.crt. */
    val dir: Path,
    val caUrl: URI,
    val crlRefresh: Duration,
    val checkEvery: Duration,
    val renewAfter: Double,
) {
    val files: IdentityFiles get() = IdentityFiles(dir)
}

/** The CN of ingest-api's server certificate, from the `servers` provisioner (docker/step-ca/server.tpl). */
const val SERVER_NAME = "ingest-api"

/**
 * step-ca's CRL (SPEC 6.2). Fetched at startup and every `ingest.tls.crl-refresh`, over TLS
 * checked against the root, and its signature checked against the intermediate that issued
 * ingest-api's own certificate (the one intermediate that issues site certificates too). A failed
 * fetch keeps the last good CRL; until there has been one, [isRevoked] says null and every
 * certificate is refused.
 */
@Singleton
@Requires(property = "ingest.tls.enabled", value = "true")
class RevocationList(private val config: TlsConfig, private val clock: Clock) {
    private val log = LoggerFactory.getLogger(RevocationList::class.java)
    private val current = AtomicReference<X509CRL?>(null)
    @Volatile private var failing = false

    /** Whether this certificate is revoked; null when no CRL has been fetched yet. */
    fun isRevoked(certificate: X509Certificate): Boolean? = current.get()?.isRevoked(certificate)

    // A short first delay, then the configured interval: a fresh instance shouldn't refuse sites for long.
    @Scheduled(initialDelay = "0s", fixedDelay = "\${ingest.tls.crl-refresh}")
    fun refresh() {
        try {
            val crl = fetch()
            current.set(crl)
            if (failing) log.info("Fetching the CRL recovered")
            failing = false
        } catch (e: Exception) {
            if (!failing) {
                val fallback = if (current.get() == null) "refusing every certificate until one is fetched" else "keeping the last one"
                log.warn("Couldn't fetch the CRL from {} ({}); {}", config.caUrl, e.message, fallback)
            }
            failing = true
        }
    }

    private fun fetch(): X509CRL {
        val root = Pem.certificates(Files.readString(config.files.rootFile)).first()
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("root", root) }) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, SecureRandom()) }
        val response = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(10)).build().use {
            it.send(
                HttpRequest.newBuilder(config.caUrl.resolve("/1.0/crl")).timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
        }
        check(response.statusCode() == 200) { "step-ca answered ${response.statusCode()}" }
        val crl = CertificateFactory.getInstance("X.509").generateCRL(response.body().inputStream()) as X509CRL
        val issuer = Pem.certificates(Files.readString(config.files.certificateFile)).getOrNull(1)
            ?: error("${config.files.certificateFile} has no intermediate to check the CRL against")
        crl.verify(issuer.publicKey)
        crl.nextUpdate?.let { check(it.toInstant().isAfter(clock.instant())) { "the CRL is out of date (next update $it)" } }
        return crl
    }
}

/** Keeps ingest-api's server certificate current, as the edge does its site certificate (SPEC 6.2). */
@Singleton
@Requires(property = "ingest.tls.enabled", value = "true")
class ServerCertificateRenewal(config: TlsConfig, json: JsonMapper, clock: Clock) {
    private val log = LoggerFactory.getLogger(ServerCertificateRenewal::class.java)
    private val renewer = CertificateRenewer(config.files, config.caUrl, config.renewAfter, SERVER_NAME, json, clock)
    @Volatile private var failing = false

    // At startup too, as the edge does: after downtime the certificate may have expired, and the
    // server would offer it to every client until the first check. Micronaut's file certificate
    // provider reloads the server's key material when the file changes.
    @Scheduled(initialDelay = "0s", fixedDelay = "\${ingest.tls.check-every}")
    fun renew() {
        try {
            val outcome = renewer.renewIfDue()
            if (outcome != CertificateRenewer.Outcome.NOT_DUE) log.info("Renewed the server certificate ({}); valid until {}", outcome, renewer.expiresAt())
            if (failing) log.info("Server certificate renewal recovered")
            failing = false
        } catch (e: Exception) {
            if (!failing) log.warn("Server certificate renewal failed, will retry: {}", e.message)
            failing = true
        }
    }
}

@io.micronaut.context.annotation.Factory
class ClockFactory {
    @Singleton
    fun clock(): Clock = Clock.systemUTC()
}
