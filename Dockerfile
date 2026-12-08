FROM clojure:temurin-21-tools-deps-trixie-slim@sha256:409995bf08397d395576129ae99a1f464cfc6e3127c578d1206a00f21f1c9876 AS builder

WORKDIR /workspace

COPY deps.edn build.clj ./
RUN clojure -P -T:build

COPY src ./src
COPY resources ./resources
RUN clojure -T:build jar

FROM gcr.io/distroless/java21-debian13:nonroot@sha256:128bd878463537eef7771b50fecf68faace9089f654a2d233f1c4f344e6817d9 AS runtime

ENV JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75.0 \
    HOME=/tmp \
    TMPDIR=/tmp

COPY --from=builder --chown=65532:65532 /workspace/target/alida-vector.jar /opt/alida-vector/alida-vector.jar

USER 65532:65532
WORKDIR /opt/alida-vector

# This is a finite batch image, not a long-running network service. Kubernetes
# observes Job completion instead of polling an in-container health endpoint.
HEALTHCHECK NONE

ENTRYPOINT ["java", "-jar", "/opt/alida-vector/alida-vector.jar"]
CMD ["crawl", "--config", "/config/alida.yml"]
