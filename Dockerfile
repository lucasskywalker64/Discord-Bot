# syntax=docker/dockerfile:1

FROM --platform=$BUILDPLATFORM maven:3.9.16-eclipse-temurin-25 AS builder

WORKDIR /build

COPY pom.xml ./
COPY frontend/ ./frontend/
COPY src/ ./src/

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -DskipTests package \
    && set -- target/DiscordBot-*.jar \
    && [ "$#" -eq 1 ] \
    && cp "$1" /build/discord-bot.jar

FROM eclipse-temurin:25-jre-alpine AS runtime-base

ARG OCI_SOURCE="https://github.com/lucasskywalker64/Discord-Bot"
ARG OCI_REVISION="unknown"
ARG OCI_VERSION="dev"
ARG OCI_CREATED="1970-01-01T00:00:00Z"

LABEL org.opencontainers.image.title="Discord-Bot" \
      org.opencontainers.image.description="Multi-guild Discord-Bot with browser-first setup and dashboards" \
      org.opencontainers.image.source="${OCI_SOURCE}" \
      org.opencontainers.image.revision="${OCI_REVISION}" \
      org.opencontainers.image.version="${OCI_VERSION}" \
      org.opencontainers.image.created="${OCI_CREATED}"

RUN apk upgrade --no-cache \
    && addgroup -g 10001 -S discordbot \
    && adduser -u 10001 -S -G discordbot -h /var/lib/discord-bot -s /sbin/nologin discordbot \
    && mkdir -p /app /var/lib/discord-bot/config \
    && chown -R 10001:10001 /app /var/lib/discord-bot \
    && chmod 0750 /var/lib/discord-bot /var/lib/discord-bot/config

WORKDIR /app

COPY --chmod=0755 docker/bootstrap-db-secret.sh /usr/local/bin/discord-bot-bootstrap
COPY --chmod=0755 docker/discord-bot /usr/local/bin/discord-bot

ENV SERVER_PORT=8080 \
    INSTALLATION_ADMIN_ADDRESS=0.0.0.0 \
    INSTALLATION_ADMIN_PORT=8081 \
    SPRING_CONFIG_ADDITIONAL_LOCATION=optional:file:/var/lib/discord-bot/config/

EXPOSE 8080 8081

VOLUME ["/var/lib/discord-bot"]

USER 10001:10001

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=6 \
    CMD ["sh", "-c", "wget -qO- \"http://127.0.0.1:${SERVER_PORT:-8080}/actuator/health/readiness\" | grep -q '\"UP\"'"]

ENTRYPOINT ["/usr/local/bin/discord-bot"]

FROM runtime-base AS ci-runtime
COPY --chown=10001:10001 prebuilt-jar/discord-bot.jar /app/discord-bot.jar

FROM runtime-base AS runtime
COPY --from=builder --chown=10001:10001 /build/discord-bot.jar /app/discord-bot.jar
