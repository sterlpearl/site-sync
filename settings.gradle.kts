plugins {
    // Lets Gradle download the JDK 25 toolchain when it isn't installed locally.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "site-sync"

include(
    "common",
    "edge-agent",
    "ingest-api",
    "event-processor",
    "fleet-sim",
    "intake-kotlin",
)
