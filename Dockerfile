FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /workspace
# Maven Central rate-limits busy CI runners (HTTP 429): retry downloads longer than the default.
ENV MAVEN_ARGS="-Daether.connector.http.retryHandler.count=6 -Daether.connector.http.retryHandler.interval=10000 -Daether.connector.http.retryHandler.intervalMax=60000"
COPY pom.xml ./
# Release builds pass the tag's version; local builds keep the pom's.
ARG VERSION=
RUN if [ -n "$VERSION" ]; then \
      mvn --batch-mode --no-transfer-progress versions:set -DnewVersion="$VERSION" -DgenerateBackupPoms=false; \
    fi
# Full plugin coordinates: no prefix lookup in Central's metadata (a CI run once failed on that step).
RUN mvn --batch-mode --no-transfer-progress org.apache.maven.plugins:maven-dependency-plugin:3.6.1:go-offline \
    || (sleep 60 && mvn --batch-mode --no-transfer-progress org.apache.maven.plugins:maven-dependency-plugin:3.6.1:go-offline)
COPY src ./src
RUN mvn --batch-mode --no-transfer-progress package -DskipTests

FROM eclipse-temurin:17-jre
RUN groupadd --system limitforge \
    && useradd --system --gid limitforge --home-dir /app --shell /usr/sbin/nologin limitforge
WORKDIR /app
COPY --from=build --chown=limitforge:limitforge /workspace/target/limitforge.jar /app/limitforge.jar
COPY --chown=limitforge:limitforge examples /app/examples
USER limitforge
# 9876: FIX 4.4 order entry. 8080: HTTP control API.
EXPOSE 9876 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=3 \
    CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /health HTTP/1.0\\r\\n\\r\\n' >&3 && grep -q ok <&3"]
ENTRYPOINT ["java", "-jar", "/app/limitforge.jar"]
CMD ["serve", "--bind", "0.0.0.0"]
