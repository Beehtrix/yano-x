# Minimal runtime image for the Yano node app-chain cluster scaffold.
# Build the integrated uber-jar first: ./gradlew :distribution:jvm:quarkusBuild
# Then (from the repo root):
#   docker build -t yano-node:local -f scaffolds/docker-compose-cluster/Dockerfile .
# Temurin 25.0.5.1 (jdk-25.0.5.1+2), the first build with the CVE-2026-114938 fix, on Ubuntu Noble like the
# earlier 25-jre tag; pinned by digest. Override with --build-arg BASE_IMAGE=... to use another Java 25 runtime.
ARG BASE_IMAGE=eclipse-temurin:25.0.5.1_2-jre-noble@sha256:22979b66470fe2b26bfe2716793388ddcc131cc6965772f1d0383c8154138fdd
FROM ${BASE_IMAGE}

WORKDIR /app
COPY distribution/jvm/build/yano.jar /app/yano-node.jar

# Config comes from YANO_* environment variables (see docker-compose.yml).
ENTRYPOINT ["java", "-jar", "/app/yano-node.jar"]
