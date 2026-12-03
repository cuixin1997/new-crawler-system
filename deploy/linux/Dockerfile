# Build from the extracted server release root, never from backend/ alone.
FROM eclipse-temurin:17-jre-jammy

RUN groupadd --gid 10001 crawler \
    && useradd --uid 10001 --gid 10001 --no-create-home --shell /usr/sbin/nologin crawler \
    && mkdir -p /opt/crawler/backend/data \
    && chmod 700 /opt/crawler/backend/data \
    && chown 10001:10001 /opt/crawler/backend/data

WORKDIR /opt/crawler/backend
COPY --chown=10001:10001 backend/out/ ./out/
# ApiServer discovers API classes from these source filenames at runtime.
COPY --chown=10001:10001 backend/api/ ./api/
COPY --chown=10001:10001 frontend/dist/ /opt/crawler/frontend/dist/
COPY --chown=10001:10001 shared/ /opt/crawler/shared/
COPY --chmod=755 deploy/linux/docker-entrypoint.sh /opt/crawler/docker-entrypoint.sh

ENV TZ=Asia/Shanghai
USER 10001:10001
EXPOSE 8080 8081
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD ["java", "-cp", "out", "release.HealthCheck"]
ENTRYPOINT ["/opt/crawler/docker-entrypoint.sh"]
CMD ["8080", "8081"]
