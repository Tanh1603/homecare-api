FROM ghcr.io/open-telemetry/opentelemetry-operator/autoinstrumentation-java:2.18.1 AS otel-agent

FROM eclipse-temurin:21-jre
WORKDIR /app

ARG SERVICE
COPY --from=otel-agent /javaagent.jar /opt/otel.jar
COPY build/services/${SERVICE}/libs/*.jar /tmp/libs/
RUN set -eu; \
    artifact="$(find /tmp/libs -type f -name '*.jar' ! -name '*-plain.jar' -print -quit)"; \
    test -n "$artifact"; \
    cp "$artifact" /app/app.jar; \
    rm -rf /tmp/libs

EXPOSE 8080 9091
ENTRYPOINT ["sh", "-c", "if [ \"${OTEL_ENABLED:-false}\" = \"true\" ]; then exec java -javaagent:/opt/otel.jar -jar /app/app.jar; else exec java -jar /app/app.jar; fi"]
