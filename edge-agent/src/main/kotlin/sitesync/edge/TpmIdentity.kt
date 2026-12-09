package sitesync.edge

import io.micronaut.context.annotation.Requires
import io.micronaut.http.ssl.CertificateProvider
import io.micronaut.json.JsonMapper
import io.micronaut.runtime.event.annotation.EventListener
import jakarta.inject.Named
import jakarta.inject.Singleton
import org.reactivestreams.Publisher
import org.slf4j.LoggerFactory
import reactor.core.publisher.Sinks
import sitesync.common.identity.CertificateRequest
import sitesync.common.identity.IdentityFiles
import sitesync.common.identity.Pem
import sitesync.common.identity.SiteKeyStore
import sitesync.common.identity.StepCaClient
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.Key
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.PrivateKey
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import kotlin.system.exitProcess

/*
 * The site key in the edge's TPM (ADR 0013 amendment 5, SPEC 6.1): PKCS#11 through the JDK's
 * SunPKCS11 provider and tpm2-pkcs11. The key is generated in the TPM and never leaves it; the
 * certificate stays in site.crt.
 */

/**
 * The tpm2-pkcs11 token labelled `site`: its key, alias [ALIAS], with the first certificate next
 * to it, because PKCS#11 finds a key through a certificate with the same ID. tpm2-pkcs11 reads
 * where the token lives (TPM2_PKCS11_STORE) and how to reach the TPM (TPM2_PKCS11_TCTI) from the
 * environment.
 */
class TpmSiteKeyStore(library: Path, pinFile: Path) : SiteKeyStore {
    private val provider: Provider = providerFor(library)
    private val keyStore: KeyStore = KeyStore.getInstance("PKCS11", provider).apply {
        load(null, Files.readString(pinFile).trim().toCharArray())
    }

    fun hasKey(): Boolean = keyStore.isKeyEntry(ALIAS)

    override fun privateKey(): PrivateKey =
        keyStore.getKey(ALIAS, null) as PrivateKey? ?: error("no key '$ALIAS' in the TPM token; enrol the site first (scripts/enrol-site.sh install-tpm)")

    /** A new P-256 key pair, generated in the TPM. It's a session object until [store]. */
    fun generate(): java.security.KeyPair =
        KeyPairGenerator.getInstance("EC", provider).apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** Keeps [key] in the token, with its first certificate. */
    fun store(key: PrivateKey, chain: List<X509Certificate>) = keyStore.setKeyEntry(ALIAS, key, null, chain.toTypedArray())

    companion object {
        const val ALIAS = "site"

        /** One SunPKCS11 provider per library, registered so JCA finds it for signatures made with its keys. */
        @Synchronized
        private fun providerFor(library: Path): Provider {
            val name = "SunPKCS11-site-sync-tpm"
            Security.getProvider(name)?.let { return it }
            val configured = Security.getProvider("SunPKCS11")
                .configure("--name=site-sync-tpm\nlibrary=$library\nslotListIndex=0\n")
            Security.addProvider(configured)
            return configured
        }
    }
}

/** Published by [RenewalWorker] after it rewrites site.crt. */
class SiteCertificateRenewed

/**
 * The HTTP client's key (micronaut.http.services.ingest.ssl.key-name: site-tpm): the TPM key with
 * the chain from site.crt, built again when renewal replaces it. The file store's equivalent is
 * Micronaut's own `micronaut.certificate.file.site-file`.
 */
@Singleton
@Named(TpmCertificateProvider.NAME)
@Requires(property = "edge.identity.key-store", value = "tpm")
class TpmCertificateProvider(private val config: SiteIdentityConfig) : CertificateProvider {
    private val log = LoggerFactory.getLogger(TpmCertificateProvider::class.java)
    private val keys by lazy { TpmSiteKeyStore(config.pkcs11Library, config.files.pinFile) }
    private val sink = Sinks.many().replay().latest<KeyStore>()

    init {
        if (config.enabled) reload()
    }

    override fun getName() = NAME

    override fun getKeyStore(): Publisher<KeyStore> = sink.asFlux()

    @EventListener
    fun onRenewed(@Suppress("UNUSED_PARAMETER") event: SiteCertificateRenewed) = reload()

    private fun reload() {
        val chain = Pem.certificates(Files.readString(config.files.certificateFile))
        sink.tryEmitNext(SingleKeyStore.of(keys.privateKey(), chain))
        log.info("Site certificate {} with its key in the TPM", chain.first().serialNumber)
    }

    companion object {
        const val NAME = "site-tpm"
    }
}

/**
 * A read-only key store holding one key entry, for Micronaut's key manager. The JDK's in-memory
 * stores (PKCS12, JKS) encode the key when it's added, which a TPM key can't be.
 */
private class SingleKeyStore(key: PrivateKey, chain: List<X509Certificate>) : KeyStoreSpi() {
    private val key = key
    private val chain: Array<Certificate> = chain.toTypedArray()
    private val created = Date()

    override fun engineGetKey(alias: String?, password: CharArray?): Key? = key.takeIf { alias == TpmSiteKeyStore.ALIAS }
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = chain.takeIf { alias == TpmSiteKeyStore.ALIAS }
    override fun engineGetCertificate(alias: String?): Certificate? = chain.first().takeIf { alias == TpmSiteKeyStore.ALIAS }
    override fun engineGetCreationDate(alias: String?): Date? = created.takeIf { alias == TpmSiteKeyStore.ALIAS }
    override fun engineAliases(): Enumeration<String> = Collections.enumeration(listOf(TpmSiteKeyStore.ALIAS))
    override fun engineContainsAlias(alias: String?) = alias == TpmSiteKeyStore.ALIAS
    override fun engineSize() = 1
    override fun engineIsKeyEntry(alias: String?) = alias == TpmSiteKeyStore.ALIAS
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?): String? = TpmSiteKeyStore.ALIAS.takeIf { cert == chain.first() }
    override fun engineLoad(stream: InputStream?, password: CharArray?) {}
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = readOnly()
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = readOnly()
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = readOnly()
    override fun engineDeleteEntry(alias: String?) = readOnly()
    override fun engineStore(stream: OutputStream?, password: CharArray?) = readOnly()

    private fun readOnly(): Nothing = throw UnsupportedOperationException("read-only")

    private class Store(spi: KeyStoreSpi) : KeyStore(spi, null, "site-sync-single")

    companion object {
        fun of(key: PrivateKey, chain: List<X509Certificate>): KeyStore =
            Store(SingleKeyStore(key, chain)).apply { load(null, null) }
    }
}

/**
 * `edge-agent enrol-tpm <site-id> <identity-dir> <ca-url> <token> [not-after]` (SPEC 6.1), run by
 * docker/tpm/enrol-tpm.sh once it has created the token and tpm.pin. Generates the key in the
 * TPM, has step-ca sign a request made with it, and writes site.crt. ca-root.crt must already be
 * in the identity directory. A site already enrolled is left alone.
 */
object TpmEnrolment {
    fun main(args: List<String>) {
        if (args.size !in 4..5) {
            System.err.println("usage: edge-agent enrol-tpm <site-id> <identity-dir> <ca-url> <token> [not-after]")
            exitProcess(2)
        }
        val library = Path.of(System.getenv("EDGE_PKCS11_LIBRARY") ?: DEFAULT_LIBRARY)
        val files = IdentityFiles(Path.of(args[1]))
        println(enrol(args[0], files, URI.create(args[2]), args[3], args.getOrNull(4), library))
    }

    fun enrol(site: String, files: IdentityFiles, caUrl: URI, token: String, notAfter: String?, library: Path): String {
        val keys = TpmSiteKeyStore(library, files.pinFile)
        if (keys.hasKey() && Files.exists(files.certificateFile)) return "enrol-tpm: $site is already enrolled in ${files.dir}; nothing to do"

        val pair = keys.generate()
        val root = Pem.certificates(Files.readString(files.rootFile)).first()
        val ca = StepCaClient(caUrl, root, JsonMapper.createDefault(), Clock.systemUTC())
        val chain = ca.sign(CertificateRequest.pem(site, pair.public, pair.private), token, notAfter)
        check(chain.first().publicKey == pair.public) { "step-ca returned a certificate for a different key" }
        check(StepCaClient.commonName(chain.first()) == site) { "step-ca returned a certificate for ${StepCaClient.commonName(chain.first())}" }
        keys.store(pair.private, chain)

        val temp = Files.createTempFile(files.dir, "site", ".crt.tmp")
        Files.writeString(temp, chain.joinToString("") { Pem.encode(it) })
        Files.move(temp, files.certificateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return "enrol-tpm: $site enrolled with its key in the TPM; certificate ${chain.first().serialNumber} in ${files.certificateFile}"
    }

    const val DEFAULT_LIBRARY = "/usr/lib/pkcs11/libtpm2_pkcs11.so"
}
