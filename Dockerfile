FROM clojure:temurin-21-tools-deps-trixie-slim@sha256:f119f0b35b738f50ac5027d741249599957390d079f2401ee2bbf5760912c440 AS builder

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

COPY --from=builder /workspace/target/alida-vector.jar /opt/alida-vector/alida-vector.jar

USER 65532:65532
WORKDIR /opt/alida-vector

# This is a finite batch image, not a long-running network service. Kubernetes
# observes Job completion instead of polling an in-container health endpoint.
HEALTHCHECK NONE

ENTRYPOINT ["java", "-jar", "/opt/alida-vector/alida-vector.jar"]
CMD ["crawl", "--config", "/config/alida.yml"]
