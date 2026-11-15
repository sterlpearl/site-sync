package sitesync.ingest

import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Context
import sitesync.common.SiteId
import java.security.MessageDigest

/** Maps a bearer token to the one site it belongs to. Tokens come from `ingest.site-tokens`. */
@Context // eager: a missing or blank token fails startup, not the first request
class SiteAuthenticator(@Property(name = "ingest.site-tokens") siteTokens: Map<String, String>) {

    private val tokens: List<Pair<ByteArray, SiteId>> = siteTokens.map { (site, token) ->
        require(token.isNotBlank()) { "ingest.site-tokens.$site is blank" }
        token.toByteArray() to SiteId(site)
    }

    /** The site for this `Authorization` header, or null if it's missing, malformed, or unknown. */
    fun siteFor(authorization: String?): SiteId? {
        val presented = authorization?.removePrefix(BEARER)?.takeIf { authorization.startsWith(BEARER) && it.isNotBlank() }
            ?.toByteArray() ?: return null
        // Compare against every token in constant time, so timing doesn't reveal a partial match.
        return tokens.fold(null as SiteId?) { found, (token, site) ->
            if (MessageDigest.isEqual(token, presented)) site else found
        }
    }

    private companion object {
        const val BEARER = "Bearer "
    }
}
