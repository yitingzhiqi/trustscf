# syntax=docker/dockerfile:1
# Flink job image for TrustSCF (ADR-0003): JDK 21 runtime, separate from the JDK 25 services.
# Build from the repository root:
#   docker build -f deploy/flink/Dockerfile -t trustscf/flink-jobs:dev .
# Base images are pinned. Override the two ARGs to pull them from a registry mirror when Docker Hub is not
# reachable (see deploy/flink/README.md).

ARG BUILDER_IMAGE=maven:3.9.11-eclipse-temurin-21
ARG FLINK_IMAGE=flink:2.2.1-java21

FROM ${BUILDER_IMAGE} AS build
WORKDIR /src
COPY flink-jobs/pom.xml flink-jobs/pom.xml
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -f flink-jobs/pom.xml dependency:go-offline
COPY flink-jobs/src flink-jobs/src
# Unit tests ran in CI already (make verify-flink); the image build only packages.
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -f flink-jobs/pom.xml package -DskipTests

FROM ${FLINK_IMAGE}
# The checkpoint volume (compose.flink.yml) is initialised from this directory: without it the volume
# is created root-owned and the flink user cannot write checkpoints, so the job never starts.
RUN mkdir -p /opt/flink/checkpoints && chown flink:flink /opt/flink/checkpoints
# Application mode: Flink picks up job jars from usrlib. The flink user from the base image runs it.
COPY --from=build --chown=flink:flink /src/flink-jobs/target/flink-jobs-0.1.0-SNAPSHOT.jar \
     /opt/flink/usrlib/trustscf-flink-jobs.jar
LABEL org.opencontainers.image.title="trustscf-flink-jobs" \
      org.opencontainers.image.description="TrustSCF Flink jobs (JDK 21): T104 IoT batch Merkle roots"
