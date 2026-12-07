# syntax=docker/dockerfile:1
# Flink job image for TrustSCF (ADR-0003): JDK 21 runtime, separate from the JDK 25 services.
# Build from the repository root:
#   docker build -f deploy/flink/Dockerfile -t trustscf/flink-telemetry:dev .
# Base images are pinned. On the Alibaba Cloud host pull them from the project's ACR mirror instead of
# Docker Hub by overriding the two ARGs (see deploy/flink/README.md).

ARG BUILDER_IMAGE=maven:3.9.11-eclipse-temurin-21
ARG FLINK_IMAGE=flink:2.2.1-java21

FROM ${BUILDER_IMAGE} AS build
WORKDIR /src
COPY spikes/flink-job/pom.xml spikes/flink-job/pom.xml
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -f spikes/flink-job/pom.xml dependency:go-offline
COPY spikes/flink-job/src spikes/flink-job/src
# Unit tests ran in CI already (make verify-flink); the image build only packages.
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -f spikes/flink-job/pom.xml package -DskipTests

FROM ${FLINK_IMAGE}
# Application mode: Flink picks up job jars from usrlib. The flink user from the base image runs it.
COPY --from=build --chown=flink:flink /src/spikes/flink-job/target/flink-job-spike-0.1.0-SNAPSHOT.jar \
     /opt/flink/usrlib/trustscf-telemetry.jar
LABEL org.opencontainers.image.title="trustscf-flink-telemetry" \
      org.opencontainers.image.description="TrustSCF T007 Kafka to ClickHouse Flink job (JDK 21)"
