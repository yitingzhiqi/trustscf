# syntax=docker/dockerfile:1
# CI build agent: JDK 25 (services, ADR-001) + JDK 21 (Flink, ADR-0003) + make + git + Docker CLI + Helm + kubectl.
# Pipeline stages run inside this image via the Docker Pipeline plugin, so the Jenkins controller
# itself needs no JDK 25 and no Maven.

# Maven is not installed: the repository pins it through ./mvnw (ADR-001).
# mvnw needs unzip: without it the wrapper silently switches to the .tar.gz distribution,
# whose checksum differs from distributionSha256Sum (pinned for the .zip), and every build fails.
ARG JDK25_IMAGE=eclipse-temurin:25.0.5.1_2-jdk-noble
ARG JDK21_IMAGE=eclipse-temurin:21.0.13.1_2-jdk-noble
ARG DOCKER_CLI_IMAGE=docker:29.10-cli
ARG HELM_IMAGE=alpine/helm:4.3.2
ARG KUBECTL_IMAGE=rancher/kubectl:v1.33.6

FROM ${JDK21_IMAGE} AS jdk21
FROM ${DOCKER_CLI_IMAGE} AS dockercli
FROM ${HELM_IMAGE} AS helm
FROM ${KUBECTL_IMAGE} AS kubectl

FROM ${JDK25_IMAGE}
RUN apt-get update \
 && apt-get install -y --no-install-recommends make git curl unzip jq openssl \
 && rm -rf /var/lib/apt/lists/*
COPY --from=jdk21 /opt/java/openjdk /opt/java/jdk21
COPY --from=dockercli /usr/local/bin/docker /usr/local/bin/docker
# buildx makes `docker build` use BuildKit; the legacy builder rejects RUN --mount (deploy/flink/Dockerfile).
COPY --from=dockercli /usr/local/libexec/docker/cli-plugins/docker-buildx /usr/local/libexec/docker/cli-plugins/docker-buildx
# Helm 4 and kubectl for the deploy stage and its smoke test (T010); static binaries.
COPY --from=helm /usr/bin/helm /usr/local/bin/helm
COPY --from=kubectl /bin/kubectl /usr/local/bin/kubectl
# make verify uses JAVA_HOME (JDK 25 from the base image); make verify-flink uses JAVA21_HOME.
ENV JAVA21_HOME=/opt/java/jdk21 \
    MAVEN_USER_HOME=/var/maven/wrapper \
    MAVEN_ARGS="-Dmaven.repo.local=/var/maven/repository"
