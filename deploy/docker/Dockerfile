# Build from the source repository root: docker build -f deploy/docker/Dockerfile .
FROM node:22-bookworm-slim AS frontend-build

WORKDIR /build/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --include=dev --no-audit --no-fund
COPY frontend/ ./
# The editor imports the SDK catalog from outside the frontend directory.
COPY shared/script-sdk.json /build/shared/script-sdk.json
RUN npm run build

FROM eclipse-temurin:17-jdk-jammy AS backend-build

WORKDIR /build/backend
COPY backend/App.java ./
COPY backend/framework/ ./framework/
COPY backend/api/ ./api/
COPY deploy/linux/HealthCheck.java deploy/linux/Configure.java /build/release/
RUN javac --release 17 -encoding UTF-8 -d out \
    App.java framework/*.java api/*.java /build/release/*.java

FROM eclipse-temurin:17-jre-jammy

RUN groupadd --gid 10001 crawler \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin crawler \
    && mkdir -p /opt/crawler/backend/data \
    && chmod 700 /opt/crawler/backend/data \
    && chown 10001:10001 /opt/crawler/backend/data

WORKDIR /opt/crawler/backend
COPY --from=backend-build --chown=10001:10001 /build/backend/out/ ./out/
# ApiServer discovers API classes from these source filenames at runtime.
COPY --from=backend-build --chown=10001:10001 /build/backend/api/ ./api/
COPY --from=frontend-build --chown=10001:10001 /build/frontend/dist/ /opt/crawler/frontend/dist/
COPY --chown=10001:10001 shared/script-sdk.json /opt/crawler/shared/script-sdk.json
COPY --chmod=755 deploy/linux/docker-entrypoint.sh /opt/crawler/docker-entrypoint.sh

ENV TZ=Asia/Shanghai
USER 10001:10001
EXPOSE 8080 8081
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD ["java", "-cp", "out", "release.HealthCheck"]
ENTRYPOINT ["/opt/crawler/docker-entrypoint.sh"]
CMD ["8080", "8081"]
