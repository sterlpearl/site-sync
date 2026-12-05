package sitesync.ingest

import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import org.slf4j.LoggerFactory
import sitesync.common.SiteId
import sitesync.common.identity.Pem
import sitesync.common.identity.StepCaClient
import java.net.URLDecoder
import java.math.BigInteger
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** SPEC 6.2: how a site proves who it is. */
enum class AuthMode { TOKEN, CERTIFICATE, BOTH }

/**
 * SPEC 6.2, 7.1: where the client certificate comes from. TLS: ingest-api's own HTTPS connection.
 * ALB: the load balancer's `X-Amzn-Mtls-Clientcert-Leaf` header, in AWS, where the load balancer
 * does mutual TLS and has already checked the chain and the CRL.
 */
enum class CertificateSource { TLS, ALB }

/** A client certificate from the load balancer's headers, or why there isn't a usable one. */
sealed interface AlbCertificate {
    data object Absent : AlbCertificate
    data class Invalid(val reason: String) : AlbCertificate
    data class Present(val certificate: X509Certificate) : AlbCertificate

    companion object {
        const val PREFIX = "x-amzn-mtls-clientcert"
        const val LEAF = "X-Amzn-Mtls-Clientcert-Leaf"
        const val SERIAL = "X-Amzn-Mtls-Clientcert-Serial-Number"

        /**
         * Reads the leaf the load balancer forwards (verify mode). Refuses any of its headers with
         * more than one value, and a serial header that doesn't match the leaf: AWS doesn't document
         * whether the load balancer removes such headers when a client sends them itself.
         */
        fun from(headers: io.micronaut.http.HttpHeaders): AlbCertificate {
            val ours = headers.names().filter { it.lowercase().startsWith(PREFIX) }
            ours.firstOrNull { headers.getAll(it).size > 1 }?.let { return Invalid("more than one $it header") }
            val leaf = headers.get(LEAF) ?: return if (ours.isEmpty()) Absent else Invalid("$LEAF is missing")
            val certificate = try {
                Pem.certificates(urlDecode(leaf)).single()
            } catch (e: Exception) {
                return Invalid("$LEAF isn't one PEM certificate: ${e.message}")
            }
            val serial = headers.get(SERIAL)?.trim()?.let { runCatching { BigInteger(it, 16) }.getOrNull() }
                ?: return Invalid("$SERIAL is missing or not hex")
            if (serial != certificate.serialNumber) return Invalid("$SERIAL doesn't match the leaf")
            return Present(certificate)
        }

        /**
         * The load balancer URL-encodes the PEM but leaves `+`, `=` and `/` as they are, so `+` is a
         * literal plus (base64), not a space as in form encoding.
         */
        fun urlDecode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8)
    }
}

/**
 * Decides which site a request comes from (SPEC 6.2, ADR 0013): its bearer token, its client
 * certificate's CN, or either, as `ingest.auth.mode` says. Null means `401`.
 */
@Context // eager: a missing or blank token fails startup, not the first request
class SiteAuthenticator(
    @Property(name = "ingest.auth.mode") private val mode: AuthMode,
    @Property(name = "ingest.auth.client-certificate") private val source: CertificateSource,
    @Property(name = "ingest.site-tokens") siteTokens: Map<String, String>,
    @Property(name = "ingest.sites") sites: Optional<List<String>>,
    private val revocations: Optional<RevocationList>,
) {
    private val log = LoggerFactory.getLogger(SiteAuthenticator::class.java)

    private val tokens: List<Pair<ByteArray, SiteId>> = siteTokens.map { (site, token) ->
        require(token.isNotBlank()) { "ingest.site-tokens.$site is blank" }
        token.toByteArray() to SiteId(site)
    }

    /** The sites a certificate may name; retiring a site removes it here (SPEC 6.1). */
    private val knownSites: Set<String> = sites.orElse(emptyList()).filter { it.isNotBlank() }.ifEmpty { siteTokens.keys.toList() }.toSet()

    /** The serial last seen for each site, so each new one is logged once. */
    private val serials = ConcurrentHashMap<String, BigInteger>()

    init {
        require(mode == AuthMode.TOKEN || source == CertificateSource.ALB || revocations.isPresent) {
            "ingest.auth.mode $mode needs ingest.tls.enabled, or ingest.auth.client-certificate alb"
        }
    }

    fun siteFor(request: HttpRequest<*>, authorization: String?): SiteId? {
        if (mode == AuthMode.TOKEN) return siteForToken(authorization)
        val certificate = when (source) {
            CertificateSource.TLS -> request.certificate.orElse(null) as? X509Certificate
            CertificateSource.ALB -> when (val alb = AlbCertificate.from(request.headers)) {
                AlbCertificate.Absent -> null
                is AlbCertificate.Present -> alb.certificate
                is AlbCertificate.Invalid -> {
                    log.warn("Refused a request with unusable load balancer certificate headers: {}", alb.reason)
                    return null
                }
            }
        }
        return when (mode) {
            AuthMode.TOKEN -> siteForToken(authorization)
            AuthMode.CERTIFICATE -> certificate?.let(::siteForCertificate)
            AuthMode.BOTH -> if (certificate != null) siteForCertificate(certificate) else siteForToken(authorization)
        }
    }

    /**
     * A certificate here already chains to the CA root (the TLS handshake checked that). It still
     * has to name a known site and not be revoked.
     */
    private fun siteForCertificate(certificate: X509Certificate): SiteId? {
        val site = StepCaClient.commonName(certificate)
        if (site !in knownSites) {
            log.warn("Refused a certificate for {}, which isn't a known site (serial {})", site, certificate.serialNumber)
            return null
        }
        // Only the enrol provisioner's site template adds this, so a server certificate (or any
        // other profile) naming a site isn't taken for it.
        val uris = certificate.subjectAlternativeNames.orEmpty().filter { it[0] == URI_SAN }.map { it[1] }
        if (uris != listOf("spiffe://site-sync/site/$site")) {
            log.warn("Refused a certificate for {} without the site's URI (serial {})", site, certificate.serialNumber)
            return null
        }
        // With the load balancer's header, the load balancer has checked the CRL already.
        val revoked = if (source == CertificateSource.ALB) false else revocations.get().isRevoked(certificate)
        when (revoked) {
            null -> return null // no CRL yet: RevocationList has logged it
            true -> {
                log.warn("Refused a revoked certificate for {} (serial {})", site, certificate.serialNumber)
                return null
            }
            false -> Unit
        }
        if (serials.put(site, certificate.serialNumber) != certificate.serialNumber) {
            log.info("Site {} presented certificate serial {}, valid until {}", site, certificate.serialNumber, certificate.notAfter.toInstant())
        }
        return SiteId(site)
    }

    /** The site for this `Authorization` header, or null if it's missing, malformed, or unknown. */
    private fun siteForToken(authorization: String?): SiteId? {
        val presented = authorization?.removePrefix(BEARER)?.takeIf { authorization.startsWith(BEARER) && it.isNotBlank() }
            ?.toByteArray() ?: return null
        // Compare against every token in constant time, so timing doesn't reveal a partial match.
        return tokens.fold(null as SiteId?) { found, (token, site) ->
            if (MessageDigest.isEqual(token, presented)) site else found
        }
    }

    private companion object {
        const val BEARER = "Bearer "
        const val URI_SAN = 6
    }
}
