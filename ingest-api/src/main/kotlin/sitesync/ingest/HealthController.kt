package sitesync.ingest

import io.micronaut.http.MediaType
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get

/** SPEC 6.2: for the load balancer's health check. Only says the process is up; it doesn't touch SQS. */
@Controller("/health")
class HealthController {
    @Get(produces = [MediaType.TEXT_PLAIN])
    fun health(): String = "ok"
}
