package sitesync.edge

import io.micronaut.context.annotation.Context
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.RequestFilter
import io.micronaut.http.annotation.ServerFilter
import java.security.MessageDigest

/** Request attribute holding the authenticated device's ID. */
const val DEVICE_ID = "sitesync.deviceId"

/**
 * Maps a device key to its device (SPEC 6.1). Keys come from `edge.device-keys`, written
 * `scanner-1=<key>,scanner-2=<key>`. Checked locally, so it works while the site is offline.
 */
@Context // eager: missing or malformed keys fail startup, not the first scan
class DeviceAuthenticator(@Property(name = "edge.device-keys") deviceKeys: String) {

    private val keys: List<Pair<ByteArray, String>> = parseDeviceKeys(deviceKeys).map { (device, key) -> key.toByteArray() to device }

    /** The device for this `Authorization` header, or null if it's missing, malformed, or unknown. */
    fun deviceFor(authorization: String?): String? {
        val presented = authorization?.takeIf { it.startsWith(BEARER) }?.removePrefix(BEARER)?.takeIf { it.isNotBlank() }
            ?.toByteArray() ?: return null
        // Compare against every key in constant time, so timing doesn't reveal a partial match.
        return keys.fold(null as String?) { found, (key, device) -> if (MessageDigest.isEqual(key, presented)) device else found }
    }

    private companion object {
        const val BEARER = "Bearer "
    }
}

/** `scanner-1=<key>,scanner-2=<key>` to device to key. Rejects blanks, duplicates, and a key used twice. */
fun parseDeviceKeys(text: String): Map<String, String> {
    val pairs = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { entry ->
        val device = entry.substringBefore('=', missingDelimiterValue = "").trim()
        val key = entry.substringAfter('=', missingDelimiterValue = "").trim()
        require(device.isNotEmpty() && key.isNotEmpty()) { "edge.device-keys: expected device=key, got '${device.ifEmpty { "?" }}=…'" }
        device to key
    }
    require(pairs.isNotEmpty()) { "edge.device-keys is empty: set EDGE_DEVICE_KEYS to device=key pairs" }
    require(pairs.map { it.first }.toSet().size == pairs.size) { "edge.device-keys names a device twice" }
    require(pairs.map { it.second }.toSet().size == pairs.size) { "edge.device-keys gives two devices the same key" }
    require(pairs.none { it.first == INTAKE_DEVICE }) { "edge.device-keys can't name a device '$INTAKE_DEVICE': receipts from intake are recorded as that device" }
    return pairs.toMap()
}

/**
 * Every edge route needs a device key (SPEC 6.1): `Authorization: Bearer <key>`, else 401.
 * Listed by path, so nothing else served by this process (a test's fake ingest-api) is affected.
 */
@ServerFilter("/scans", "/scans/**", "/inventory", "/inventory/**", "/sync", "/sync/**")
class DeviceAuthFilter(private val auth: DeviceAuthenticator) {

    @RequestFilter
    fun authenticate(request: HttpRequest<*>): HttpResponse<*>? {
        val device = auth.deviceFor(request.headers.get(HttpHeaders.AUTHORIZATION))
            ?: return HttpResponse.unauthorized<Any>().header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        request.setAttribute(DEVICE_ID, device)
        return null // carry on to the controller
    }
}
