package sitesync.ingest

import io.micronaut.http.HttpRequest
import sitesync.common.SiteId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

/**
 * A certificate is checked against the clock on every request, not only at the handshake: a
 * connection can stay open after its certificate expires (SPEC 6.2). Through the load balancer's
 * header, so no TLS is needed here.
 */
class SiteAuthenticatorValidityTest {
    private val leaf = TestSites.leaf("site-a")

    private fun authenticatorAt(instant: Instant) =
        SiteAuthenticator(CertificateSource.ALB, listOf("site-a"), Optional.empty(), Clock.fixed(instant, ZoneOffset.UTC))

    private fun request() = HttpRequest.POST("/v1/sites/site-a/heartbeat", "").apply {
        TestSites.albHeaders(leaf).forEach { (name, value) -> header(name, value) }
    }

    @Test
    fun `a certificate within its validity is the site`() {
        assertEquals(SiteId("site-a"), authenticatorAt(leaf.notAfter.toInstant().minusSeconds(1)).siteFor(request()))
    }

    @Test
    fun `an expired certificate is refused`() {
        assertNull(authenticatorAt(leaf.notAfter.toInstant().plusSeconds(1)).siteFor(request()))
    }

    @Test
    fun `a certificate not yet valid is refused`() {
        assertNull(authenticatorAt(leaf.notBefore.toInstant().minusSeconds(1)).siteFor(request()))
    }
}
