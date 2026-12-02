# syntax=docker/dockerfile:1.7

# Stage 1: Build stage
FROM dhi.io/eclipse-temurin:21-jdk-debian-dev AS builder

WORKDIR /app

ENV KOTLIN_CLI_NO_WELCOME_BANNER=1

# Install the downloader required by the Kotlin wrapper in the DHI dev image.
RUN apt-get update && \
    apt-get install -y --no-install-recommends curl gzip ca-certificates && \
    rm -rf /var/lib/apt/lists/*

COPY kotlin kotlin.bat project.yaml module.yaml libs.versions.toml ./
COPY src ./src
COPY resources ./resources

RUN --mount=type=cache,id=kotlin-bootstrap,target=/root/.cache/JetBrains/Kotlin/cli \
    --mount=type=cache,id=kotlin-shared,target=/root/.cache/JetBrains/Kotlin \
    chmod +x ./kotlin && \
    ./kotlin package -f executable-jar && \
    find build/tasks -name "*-executable.jar" \
      -exec cp {} /app/app.jar \; && \
    test -s /app/app.jar

# Stage 2: Minimal Java runtime
FROM dhi.io/eclipse-temurin:21-alpine3.23

WORKDIR /app

COPY --from=builder --chown=65532:65532 /app/app.jar /app/app.jar

# DHI runtime images use a non-root user by default.
USER 65532:65532

EXPOSE 80

# The container has little CPU (0.25), so most of the CPU at startup goes into the JIT compilers and the GC threads,
# and the container gets throttled. These flags reduce that:
# - SerialGC: no parallel GC threads (the heap is small, the pauses are short)
# - TieredStopAtLevel=1: only the fast C1 compiler (much less compile work, plenty fast for this workload)
# - AutoCreateSharedArchive: stores the loaded classes in a CDS archive on the first start, later starts (and
#   restarts of the container) load them from there instead of parsing and verifying them again
# - MaxRAMPercentage: a heap of ~280 MB of the 512 MB limit (instead of 128 MB), so the GC runs less often; the rest
#   is left for metaspace, code cache, threads and direct buffers
# The JVM reads JAVA_TOOL_OPTIONS itself (the runtime image has no shell), set it to override the flags.
ENV JAVA_TOOL_OPTIONS="-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:MaxRAMPercentage=55 -XX:ReservedCodeCacheSize=48m -XX:+ExitOnOutOfMemoryError -Xss512k -XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=/tmp/app-cds.jsa"

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
