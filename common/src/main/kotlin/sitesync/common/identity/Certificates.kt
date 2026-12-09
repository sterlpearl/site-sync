package sitesync.common.identity

import io.micronaut.json.JsonMapper
import io.micronaut.serde.annotation.Serdeable
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.net.Socket
import java.security.Principal
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/*
 * Certificates from step-ca (ADR 0013), shared by edge-agent (its site certificate, SPEC 6.1) and
 * ingest-api (its server certificate, SPEC 6.2). JDK only: no crypto library.
 */

/** An identity directory as enrolment writes it (docker/step-ca/enrol.sh). */
data class IdentityFiles(val dir: Path) {
    /** The certificate followed by the intermediate. */
    val certificateFile: Path get() = dir.resolve("site.crt")
    /** ECDSA P-256, PKCS#8 PEM. */
    val keyFile: Path get() = dir.resolve("site.key")
    val rootFile: Path get() = dir.resolve("ca-root.crt")
    /** With the key in a TPM: the token's user PIN (ADR 0013 amendment 5). */
    val pinFile: Path get() = dir.resolve("tpm.pin")
}

/**
 * Where the site's private key lives. The key never leaves the edge: step-ca only ever sees
 * signatures made with it. A file here, or the edge's TPM (edge-agent's TpmSiteKeyStore, ADR 0013
 * amendment 5), whose keys can't be encoded: code using the key only signs with it.
 */
interface SiteKeyStore {
    fun privateKey(): PrivateKey
}

/** The key as a PKCS#8 PEM file, readable only by the agent (scripts/enrol-site.sh writes it). */
class FileSiteKeyStore(private val file: Path) : SiteKeyStore {
    override fun privateKey(): PrivateKey = Pem.privateKey(Files.readString(file))
}

object Pem {
    private val certificates = CertificateFactory.getInstance("X.509")

    fun certificates(pem: String): List<X509Certificate> =
        certificates.generateCertificates(ByteArrayInputStream(pem.toByteArray())).map { it as X509Certificate }
            .also { require(it.isNotEmpty()) { "no certificate in PEM" } }

    /** An EC private key from PKCS#8 PEM ("BEGIN PRIVATE KEY"). */
    fun privateKey(pem: String): PrivateKey {
        require("BEGIN PRIVATE KEY" in pem) { "expected a PKCS#8 key (BEGIN PRIVATE KEY)" }
        val der = Base64.getMimeDecoder().decode(
            pem.substringAfter("-----BEGIN PRIVATE KEY-----").substringBefore("-----END PRIVATE KEY-----"),
        )
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
    }

    fun encode(certificate: X509Certificate): String =
        "-----BEGIN CERTIFICATE-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(certificate.encoded) +
            "\n-----END CERTIFICATE-----\n"
}

@Serdeable
data class RenewResponse(val crt: String, val ca: String, val certChain: List<String>? = null)

class RenewalRefusedException(message: String) : Exception(message)

/**
 * step-ca's renew API, with the JDK's HTTP client. Two ways in, both keeping the same key:
 *  - [renew]: POST /1.0/renew over mutual TLS with the current, unexpired certificate;
 *  - [renewExpired]: the same request with a bearer JWT instead, because an expired certificate
 *    can't complete a TLS handshake. The JWT is ES256, signed with the site key, with the chain in
 *    its x5cInsecure header. step-ca accepts it only with allowRenewalAfterExpiry.
 */
class StepCaClient(
    caUrl: URI,
    private val root: X509Certificate,
    private val json: JsonMapper,
    private val clock: Clock,
) {
    private val renewUri = caUrl.resolve("/1.0/renew")
    private val signUri = caUrl.resolve("/1.0/sign")
    private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("root", root) })
    }

    fun renew(chain: List<X509Certificate>, key: PrivateKey): List<X509Certificate> {
        val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(FixedKeyManager(key, chain)), trust.trustManagers, SecureRandom()) }
        return post(client(tls), HttpRequest.newBuilder(renewUri).POST(HttpRequest.BodyPublishers.noBody()))
    }

    /**
     * Enrolment: step-ca signs [csr] (PEM) for the holder of the one-time [token]. [notAfter] is
     * step's lifetime syntax (e.g. `1m`); null means the provisioner's default.
     */
    fun sign(csr: String, token: String, notAfter: String? = null): List<X509Certificate> {
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, SecureRandom()) }
        val body = buildMap { put("csr", csr); put("ott", token); notAfter?.let { put("notAfter", it) } }
        return post(
            client(tls),
            HttpRequest.newBuilder(signUri).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))),
        )
    }

    fun renewExpired(chain: List<X509Certificate>, key: PrivateKey): List<X509Certificate> {
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, SecureRandom()) }
        val token = renewToken(chain, key)
        return post(client(tls), HttpRequest.newBuilder(renewUri).header("Authorization", "Bearer $token").POST(HttpRequest.BodyPublishers.noBody()))
    }

    private fun client(tls: SSLContext) = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(10)).build()

    private fun post(client: HttpClient, request: HttpRequest.Builder): List<X509Certificate> {
        val response = client.use { it.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString()) }
        if (response.statusCode() != 201 && response.statusCode() != 200) {
            throw RenewalRefusedException("step-ca answered ${response.statusCode()}: ${response.body().take(200)}")
        }
        val body = json.readValue(response.body(), RenewResponse::class.java)
            ?: throw RenewalRefusedException("step-ca answered ${response.statusCode()} with no body")
        val pems = body.certChain?.takeIf { it.isNotEmpty() } ?: listOf(body.crt, body.ca)
        return pems.flatMap { Pem.certificates(it) }
    }

    /** The renew token step-ca checks: the chain verifies to its root, the leaf key signs it. */
    fun renewToken(chain: List<X509Certificate>, key: PrivateKey): String {
        val now = clock.instant().epochSecond
        val header = mapOf(
            "alg" to "ES256",
            "typ" to "JWT",
            "x5cInsecure" to chain.map { Base64.getEncoder().encodeToString(it.encoded) },
        )
        val claims = mapOf(
            "iss" to "step-ca-client/1.0",
            "sub" to commonName(chain.first()),
            "aud" to renewUri.toString(),
            "iat" to now,
            "nbf" to now,
            "exp" to now + 300,
            // step-ca records every jti and refuses one it has seen.
            "jti" to UUID.randomUUID().toString(),
        )
        val signingInput = "${b64url(json.writeValueAsBytes(header))}.${b64url(json.writeValueAsBytes(claims))}"
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(signingInput.toByteArray())
            sign()
        }
        return "$signingInput.${b64url(Jose.derToRaw(der, 32))}"
    }

    private fun b64url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    companion object {
        fun commonName(certificate: X509Certificate): String =
            certificate.subjectX500Principal.name.split(",").map(String::trim).first { it.startsWith("CN=") }.removePrefix("CN=")
    }
}

object Jose {
    /** A DER ECDSA signature (SEQUENCE of two INTEGERs) as JOSE's fixed-width r || s. */
    fun derToRaw(der: ByteArray, size: Int): ByteArray {
        var i = 0
        require(der[i++] == 0x30.toByte()) { "not a DER sequence" }
        if (der[i].toInt() and 0x80 != 0) i += (der[i].toInt() and 0x7f) + 1 else i++
        fun integer(): ByteArray {
            require(der[i++] == 0x02.toByte()) { "not a DER integer" }
            val length = der[i++].toInt()
            val value = der.copyOfRange(i, i + length)
            i += length
            val trimmed = value.dropWhile { it == 0.toByte() }.toByteArray()
            require(trimmed.size <= size) { "integer longer than $size bytes" }
            return ByteArray(size - trimmed.size) + trimmed
        }
        return integer() + integer()
    }
}

/**
 * Renews a certificate once [renewAfter] of its lifetime has passed: over mutual TLS while it's
 * valid, with a renew token once it has expired. The new certificate replaces the file
 * atomically (a temp file, then a rename), so a reader never sees half of one.
 */
class CertificateRenewer(
    private val files: IdentityFiles,
    private val caUrl: URI,
    private val renewAfter: Double,
    /** The CN the certificate must have; anything else is refused before contacting step-ca. */
    private val expectedName: String,
    private val json: JsonMapper,
    private val clock: Clock,
    private val keys: SiteKeyStore = FileSiteKeyStore(files.keyFile),
) {
    enum class Outcome { NOT_DUE, RENEWED, RENEWED_AFTER_EXPIRY }

    /** Renews if due; throws if the certificate is missing or step-ca refuses. */
    fun renewIfDue(): Outcome {
        check(Files.exists(files.certificateFile)) { "no certificate at ${files.certificateFile}; enrol it first (scripts/enrol-site.sh)" }
        val chain = Pem.certificates(Files.readString(files.certificateFile))
        val leaf = chain.first()
        val cn = StepCaClient.commonName(leaf)
        check(cn == expectedName) { "the certificate is for $cn, but this is $expectedName" }

        val now = clock.instant()
        val notBefore = leaf.notBefore.toInstant()
        val notAfter = leaf.notAfter.toInstant()
        val renewAt = notBefore.plusMillis((Duration.between(notBefore, notAfter).toMillis() * renewAfter).toLong())
        if (now.isBefore(renewAt)) return Outcome.NOT_DUE

        val ca = StepCaClient(caUrl, Pem.certificates(Files.readString(files.rootFile)).first(), json, clock)
        val key = keys.privateKey()
        val expired = !now.isBefore(notAfter)
        val renewed = if (expired) ca.renewExpired(chain, key) else ca.renew(chain, key)
        check(renewed.first().publicKey == leaf.publicKey) { "step-ca returned a certificate for a different key" }
        write(renewed)
        return if (expired) Outcome.RENEWED_AFTER_EXPIRY else Outcome.RENEWED
    }

    fun expiresAt() = Pem.certificates(Files.readString(files.certificateFile)).first().notAfter.toInstant()

    private fun write(chain: List<X509Certificate>) {
        val temp = Files.createTempFile(files.dir, "site", ".crt.tmp")
        Files.writeString(temp, chain.joinToString("") { Pem.encode(it) })
        Files.move(temp, files.certificateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * Presents one key and chain as a TLS client. Unlike a key store, it holds the key object itself,
 * so a TPM key, which has no encoded form, works too (ADR 0013 amendment 5).
 */
class FixedKeyManager(private val key: PrivateKey, chain: List<X509Certificate>) : X509ExtendedKeyManager() {
    private val chain = chain.toTypedArray()
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS
    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = ALIAS
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    override fun getCertificateChain(alias: String?) = if (alias == ALIAS) chain else null
    override fun getPrivateKey(alias: String?) = if (alias == ALIAS) key else null

    private companion object {
        const val ALIAS = "site"
    }
}

/**
 * A PKCS#10 certificate request for an EC P-256 key, signed by it (ECDSA with SHA-256). The JDK
 * has no public API for one. Like `step ca certificate`, it asks for the CN and names it as a DNS
 * SAN too: step-ca's JWK provisioner requires the request's SANs to equal the token's, which are
 * the subject by default. The site template then sets the certificate's real SANs (SPEC 6.1).
 */
object CertificateRequest {
    fun pem(commonName: String, publicKey: java.security.PublicKey, privateKey: PrivateKey): String {
        val name = seq(set(seq(OID_CN + der(0x0c, commonName.toByteArray()))))
        val san = seq(der(0x82, commonName.toByteArray()))
        val extensions = seq(seq(OID_SAN + der(0x04, san)))
        val attributes = der(0xa0, seq(OID_EXTENSION_REQUEST + set(extensions)))
        val info = seq(byteArrayOf(0x02, 0x01, 0x00) + name + publicKey.encoded + attributes)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(info)
            sign()
        }
        val request = seq(info + seq(OID_ECDSA_SHA256) + der(0x03, byteArrayOf(0) + signature))
        return "-----BEGIN CERTIFICATE REQUEST-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(request) +
            "\n-----END CERTIFICATE REQUEST-----\n"
    }

    private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
    private val OID_SAN = byteArrayOf(0x06, 0x03, 0x55, 0x1d, 0x11)
    private val OID_EXTENSION_REQUEST = byteArrayOf(0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x09, 0x0e)
    private val OID_ECDSA_SHA256 = byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)

    private fun seq(content: ByteArray) = der(0x30, content)
    private fun set(content: ByteArray) = der(0x31, content)

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val n = content.size
        val length = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + content
    }
}

