# CARML Docker image for executing RML mappings.
#
# Build (from carml-jar/ directory):
#   mvn clean install -Pslim,quick
#   docker build --build-arg JAR_FILE=carml-app/carml-app-rdf4j/target/carml-jar-rdf4j-*.jar -t carml .
#
#   The `slim` profile is required, and `clean` with it: it keeps DuckDB's JNI libraries out of the
#   shaded jar and extracts them to target/native/ instead, and this image copies the Linux one next
#   to the jar. DuckDB's driver unpacks an embedded library to a fresh temporary file per process,
#   which never warms up.
#
#   Building without `slim` and copying the library anyway does nothing: the driver prefers the
#   classpath resource whenever one is present, so a fat jar silently keeps unpacking. Without
#   `clean`, the shade plugin re-shades the previous jar and the exclusion never applies — check that
#   target/original-*.jar is a few kilobytes, not ~138 MB.
#
#   The architecture is handled automatically: the image takes the library matching the platform it
#   is being built for, so `docker build --platform linux/amd64` and a native arm64 build both get
#   the right one without extra arguments.
#
#   For the Jena flavour, override both arguments together:
#     docker build --build-arg JAR_FILE=carml-app/carml-app-jena/target/carml-jar-jena-*.jar \
#                  --build-arg NATIVE_DIR=carml-app/carml-app-jena/target/native -t carml .
#
# Usage:
#   docker run -v /path/to/data:/data carml map -m /data/mapping.ttl -F nt
#
# Evaluator selection:
#   -E auto            Best evaluator per view (default)
#   -E in-process-db   Force in-process database evaluator for all views
#   -E reactive        Force reactive evaluator for all views
#
# Spill-to-disk (for larger-than-memory datasets):
#   The --spill-to-disk flag stores the in-process database file and temporary spill files
#   in /carml-spill inside the container. Mount a host directory or Docker volume there to
#   avoid filling the container's writable layer:
#
#   docker run -v /path/to/data:/data -v /tmp/carml-spill:/carml-spill \
#     carml map --spill-to-disk -m /data/mapping.ttl -F nt
#
#   The in-process DB automatically halves its memory budget and adjusts thread count to
#   fit within the container's memory limit. Minimum 512 MB container memory recommended.
#
# GC tuning:
#   The default GC is G1GC, which is optimal for the in-process-db evaluator (Arrow batch
#   transfers). For reactive-only workloads, ZGC may improve throughput under high
#   GC pressure. Override via JAVA_TOOL_OPTIONS:
#
#   docker run -e JAVA_TOOL_OPTIONS="--add-opens=java.base/java.nio=ALL-UNNAMED -XX:+UseZGC" \
#     -v /path/to/data:/data carml map -E reactive -m /data/mapping.ttl -F nt

FROM ghcr.io/graalvm/jdk-community:25

# Install minimal utilities
RUN microdnf install -y findutils && microdnf clean all

# Copy application JAR
ARG JAR_FILE
COPY ${JAR_FILE} /app/app.jar

# DuckDB's JNI library, which the `slim` build leaves out of the jar. It has to keep its original
# name and sit in the jar's own directory: the driver derives the file name from os.name/os.arch and
# resolves it against the directory the jar was loaded from, so no JVM flag is involved.
#
# TARGETARCH is set by BuildKit and takes exactly the values DuckDB uses in its file names (amd64,
# arm64), so the right library is picked for the image being built rather than for whoever is
# building it. Hardcoding amd64 here silently produced an arm64 image carrying an amd64 library.
#
# NATIVE_DIR has to name the same flavour as JAR_FILE — override both together, or neither. The
# libraries are identical across flavours (they come from the same dependency), but the directory
# only exists for a flavour that was actually built with -Pslim.
ARG TARGETARCH
ARG NATIVE_DIR=carml-app/carml-app-rdf4j/target/native
COPY ${NATIVE_DIR}/libduckdb_java.so_linux_${TARGETARCH} /app/

# Arrow memory access needs --add-opens. The second flag stops the Java 24+ warning for Arrow's use of Unsafe.
ENV JAVA_TOOL_OPTIONS="--add-opens=java.base/java.nio=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow"

# Spill-to-disk directory for the in-process database file and intermediate spill files.
# The in-process DB's temp_directory is set to this path when --spill-to-disk is used.
# Mount a host directory or Docker volume here for larger-than-memory datasets.
RUN mkdir -p /carml-spill

# Generate CDS archive for faster startup
RUN java -XX:ArchiveClassesAtExit=/app/carml.jsa -jar /app/app.jar map --help > /dev/null 2>&1 || true

# Run as non-root to avoid creating root-owned files in mounted volumes.
RUN mkdir -p /data && chown 1000:1000 /carml-spill /data
USER 1000

WORKDIR /data

ENTRYPOINT ["java", "-XX:SharedArchiveFile=/app/carml.jsa", "-jar", "/app/app.jar"]
