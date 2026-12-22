FROM eclipse-temurin:21-jre
WORKDIR /app

ARG SERVICE
COPY build/services/${SERVICE}/libs/*.jar /tmp/libs/
RUN set -eu; \
    artifact="$(find /tmp/libs -type f -name '*.jar' ! -name '*-plain.jar' -print -quit)"; \
    test -n "$artifact"; \
    cp "$artifact" /app/app.jar; \
    rm -rf /tmp/libs

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]