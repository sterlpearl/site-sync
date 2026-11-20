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
import javax.net.ssl.KeyManagerFactory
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
}

/**
 * Where the site's private key lives. The key never leaves the edge: step-ca only ever sees
 * signatures made with it. Only a file store exists so far; a TPM-backed store (ADR 0013, for
 * edges that have one) is a follow-up.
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
    private val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("root", root) })
    }

    fun renew(chain: List<X509Certificate>, key: PrivateKey): List<X509Certificate> {
        val password = CharArray(0)
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(KeyStore.getInstance("PKCS12").apply { load(null); setKeyEntry("site", key, password, chain.toTypedArray()) }, password)
        }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, SecureRandom()) }
        return post(client(tls), HttpRequest.newBuilder(renewUri))
    }

    fun renewExpired(chain: List<X509Certificate>, key: PrivateKey): List<X509Certificate> {
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, SecureRandom()) }
        val token = renewToken(chain, key)
        return post(client(tls), HttpRequest.newBuilder(renewUri).header("Authorization", "Bearer $token"))
    }

    private fun client(tls: SSLContext) = HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(10)).build()

    private fun post(client: HttpClient, request: HttpRequest.Builder): List<X509Certificate> {
        val response = client.use {
            it.send(request.POST(HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString())
        }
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
