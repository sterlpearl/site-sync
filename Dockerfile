# One build stage for all services, then a small runtime image per service.
# docker compose builds each target; BuildKit runs the shared build stage once.

FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon --console=plain \
        :edge-agent:shadowJar :ingest-api:shadowJar :event-processor:shadowJar

FROM eclipse-temurin:25-jre AS runtime
WORKDIR /app
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

FROM runtime AS edge-agent
COPY --from=build /src/edge-agent/build/libs/*-all.jar /app/app.jar
VOLUME /data

FROM runtime AS ingest-api
COPY --from=build /src/ingest-api/build/libs/*-all.jar /app/app.jar

FROM runtime AS event-processor
COPY --from=build /src/event-processor/build/libs/*-all.jar /app/app.jar
