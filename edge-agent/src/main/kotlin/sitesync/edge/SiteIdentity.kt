package sitesync.edge

import io.micronaut.context.annotation.ConfigurationInject
import io.micronaut.context.annotation.ConfigurationProperties
import io.micronaut.context.annotation.Property
import io.micronaut.context.event.ApplicationEventPublisher
import io.micronaut.context.event.StartupEvent
import io.micronaut.json.JsonMapper
import io.micronaut.runtime.event.annotation.EventListener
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
import sitesync.common.identity.CertificateRenewer
import sitesync.common.identity.CertificateRenewer.Outcome
import sitesync.common.identity.FileSiteKeyStore
import sitesync.common.identity.IdentityFiles
import sitesync.common.identity.Pem
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/** The site's certificate (ADR 0013, SPEC 6.1). */
@ConfigurationProperties("edge.identity")
data class SiteIdentityConfig @ConfigurationInject constructor(
    val enabled: Boolean,
    /** Holds site.crt (certificate + intermediate), ca-root.crt, and site.key (PKCS#8) or the TPM token. */
    val dir: Path,
    val caUrl: URI,
    val checkEvery: Duration,
    /** Renew once this share of the certificate's lifetime has passed (ADR 0013: about two-thirds). */
    val renewAfter: Double,
    /** Where the key is: `file` (site.key) or `tpm` (ADR 0013 amendment 5). */
    val keyStore: KeyStoreKind,
    /** tpm2-pkcs11, for the `tpm` store. */
    val pkcs11Library: Path,
) {
    enum class KeyStoreKind { FILE, TPM }

    val files: IdentityFiles get() = IdentityFiles(dir)
}

/** What GET /sync/status reports about the certificate (null without one). */
@Singleton
class SiteIdentity(private val config: SiteIdentityConfig) {
    fun expiresAt(): Instant? =
        if (!config.enabled || !Files.exists(config.files.certificateFile)) null
        else Pem.certificates(Files.readString(config.files.certificateFile)).first().notAfter.toInstant()
}

/**
 * Keeps the site certificate current (SPEC 6.1). Every [SiteIdentityConfig.checkEvery] it renews
 * once [SiteIdentityConfig.renewAfter] of the lifetime has passed (see [CertificateRenewer]).
 * Scanning and the outbox never depend on this, so a failure is only logged.
 */
@Singleton
class RenewalWorker(
    private val config: SiteIdentityConfig,
    json: JsonMapper,
    clock: Clock,
    @Property(name = "edge.site-id") siteId: String,
    private val events: ApplicationEventPublisher<SiteCertificateRenewed>,
) {
    private val log = LoggerFactory.getLogger(RenewalWorker::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("renewal"))
    private val renewer by lazy {
        val keys = when (config.keyStore) {
            SiteIdentityConfig.KeyStoreKind.FILE -> FileSiteKeyStore(config.files.keyFile)
            SiteIdentityConfig.KeyStoreKind.TPM -> TpmSiteKeyStore(config.pkcs11Library, config.files.pinFile)
        }
        CertificateRenewer(config.files, config.caUrl, config.renewAfter, siteId, json, clock, keys)
    }

    @EventListener
    fun start(@Suppress("UNUSED_PARAMETER") event: StartupEvent) {
        if (!config.enabled) {
            log.info("Site certificate disabled (edge.identity.enabled=false)")
            return
        }
        scope.launch { run() }
    }

    @PreDestroy
    fun stop() = runBlocking { scope.coroutineContext.job.cancelAndJoin() }

    private suspend fun run() {
        var failing = false
        while (currentCoroutineContext().isActive) {
            try {
                renewIfDue()
                if (failing) log.info("Certificate renewal recovered")
                failing = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!failing) log.warn("Certificate renewal failed, will retry every {}: {}", config.checkEvery, e.message)
                failing = true
            }
            delay(config.checkEvery.toKotlinDuration())
        }
    }

    /** Renews if due; throws if the certificate is missing or step-ca refuses. */
    fun renewIfDue(): Outcome = renewer.renewIfDue().also {
        if (it != Outcome.NOT_DUE) {
            events.publishEvent(SiteCertificateRenewed())
            log.info("Renewed the site certificate{}; valid until {}", if (it == Outcome.RENEWED_AFTER_EXPIRY) " after it expired" else "", renewer.expiresAt())
        }
    }
}
