package sitesync.edge

import io.micronaut.http.MutableHttpRequest
import io.micronaut.http.annotation.ClientFilter
import io.micronaut.http.annotation.RequestFilter

/** Test requests to the edge API carry scanner-1's key, unless a test set its own Authorization. */
@ClientFilter("/scans", "/scans/**", "/inventory", "/inventory/**", "/sync", "/sync/**")
class TestDeviceKey {
    @RequestFilter
    fun addKey(request: MutableHttpRequest<*>) {
        if (!request.headers.contains("Authorization")) request.bearerAuth(SCANNER_1_KEY)
    }

    companion object {
        const val SCANNER_1_KEY = "test-key-scanner-1"
    }
}
