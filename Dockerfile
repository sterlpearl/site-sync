# One build stage for all services, then a small runtime image per service.
# docker compose builds each target; BuildKit runs the shared build stage once.

# The jars don't depend on the CPU, so the build always runs on the builder's own platform. An
# ARM64 image for the Graviton tasks and nodes, built on an x86 machine such as the deploy
# workflow's runner, then needs no emulation: only the runtime stages are ARM64, and they only copy.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
# intake-kotlin's embedding model is downloaded once into a cache and checked by SHA-256 on every
# build, then copied out of the cache so the intake-kotlin stage can take it.
RUN --mount=type=cache,target=/root/.gradle \
    --mount=type=cache,target=/src/intake-kotlin/build/embedding-model \
    ./gradlew --no-daemon --console=plain \
        :edge-agent:shadowJar :ingest-api:shadowJar :event-processor:shadowJar \
        :intake-kotlin:shadowJar :intake-kotlin:downloadEmbeddingModel \
    && cp -r intake-kotlin/build/embedding-model /src/intake-kotlin-model

FROM eclipse-temurin:25-jre AS runtime
WORKDIR /app
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

FROM runtime AS edge-agent
COPY --from=build /src/edge-agent/build/libs/*-all.jar /app/app.jar
VOLUME /data

# The edge with its site key in a TPM (ADR 0013 amendment 5, SPEC 6.1). Not used by compose.
# Enrol with scripts/enrol-site.sh install-tpm; run with --device /dev/tpmrm0 and the identity
# directory at /identity (the token lives in it, so TPM2_PKCS11_STORE follows it).
FROM edge-agent AS edge-agent-tpm
COPY docker/tpm/install-tpm.sh /tmp/install-tpm.sh
RUN bash /tmp/install-tpm.sh && rm /tmp/install-tpm.sh
COPY docker/tpm/enrol-tpm.sh /usr/local/bin/enrol-tpm
ENV EDGE_KEY_STORE=tpm \
    EDGE_IDENTITY_DIR=/identity \
    TPM2_PKCS11_STORE=/identity/tpm2-pkcs11 \
    TPM2_PKCS11_TCTI=device:/dev/tpmrm0 \
    TPM2TOOLS_TCTI=device:/dev/tpmrm0

FROM runtime AS ingest-api
COPY --from=build /src/ingest-api/build/libs/*-all.jar /app/app.jar

FROM runtime AS event-processor
COPY --from=build /src/event-processor/build/libs/*-all.jar /app/app.jar

# The Kotlin intake (SPEC 6.9), with all-MiniLM-L6-v2's files, pinned by SHA-256 in its build, so it
# never downloads at runtime. compose runs it with the intake-kotlin profile.
FROM runtime AS intake-kotlin
COPY --from=build /src/intake-kotlin/build/libs/*-all.jar /app/app.jar
COPY --from=build /src/intake-kotlin-model /app/model
EXPOSE 3000 3001

# --- Power-cut drill only (scripts/drill-powercut.sh, SPEC 7). Never built by compose. ---
# LazyFS (https://github.com/dsrhaslab/lazyfs) is a FUSE file system that keeps writes in its own
# cache until they're fsynced, and drops them on command: a power cut for one directory.
FROM eclipse-temurin:25-jre AS lazyfs-build
ARG LAZYFS_COMMIT=045a0b3a1126725e693934e29d3ba15e08cc39ec # tag 0.3.1
# CMake 4 refuses LazyFS's vendored dependencies, which declare compatibility with CMake < 3.5.
ENV CMAKE_POLICY_VERSION_MINIMUM=3.5
RUN apt-get update && apt-get install -y --no-install-recommends \
        g++ cmake make git ca-certificates libfuse3-dev \
    && git clone https://github.com/dsrhaslab/lazyfs.git /opt/lazyfs \
    && cd /opt/lazyfs && git checkout --quiet "$LAZYFS_COMMIT" \
    && cd libs/libpcache && ./build.sh \
    && cd /opt/lazyfs/lazyfs && ./build.sh

FROM edge-agent AS edge-agent-powercut
RUN apt-get update && apt-get install -y --no-install-recommends fuse3 procps && rm -rf /var/lib/apt/lists/*
COPY --from=lazyfs-build /opt/lazyfs/libs/libpcache/build /opt/lazyfs/libs/libpcache/build
COPY --from=lazyfs-build /opt/lazyfs/lazyfs/build/lazyfs /opt/lazyfs/lazyfs/build/lazyfs
COPY docker/powercut/lazyfs.toml /etc/lazyfs.toml
COPY docker/powercut/start.sh /usr/local/bin/start-powercut
ENV LD_LIBRARY_PATH=/opt/lazyfs/libs/libpcache/build:/opt/lazyfs/libs/libpcache/build/_deps/spdlog-build
ENTRYPOINT ["start-powercut"]
