# syntax=docker/dockerfile:1
# Runtime image for any TrustSCF Spring Boot service (JDK 25, ADR-001).
# The jar is built beforehand by `make verify` (CI does that in the "Verify" stage); this file only
# packages it, so the image never contains Maven or sources. Build context = the module's target/ dir:
#   docker build -f deploy/docker/spring-boot-service.Dockerfile \
#     --build-arg JAR=vm-web-0.1.0-SNAPSHOT.jar -t trustscf/vm-web:dev spikes/version-matrix/vm-web/target

ARG RUNTIME_IMAGE=eclipse-temurin:25.0.5.1_2-jre-noble

FROM ${RUNTIME_IMAGE} AS extract
ARG JAR
WORKDIR /work
COPY ${JAR} app.jar
# Spring Boot layered extraction: dependencies change rarely, application classes often, so they go
# into separate image layers and a code change re-ships only a few hundred KB.
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM ${RUNTIME_IMAGE}
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY --from=extract /work/extracted/dependencies/ ./
COPY --from=extract /work/extracted/spring-boot-loader/ ./
COPY --from=extract /work/extracted/snapshot-dependencies/ ./
COPY --from=extract /work/extracted/application/ ./
USER 10001:10001
EXPOSE 8080
# Container-aware heap; JAVA_OPTS lets Helm add flags without rebuilding the image.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS org.springframework.boot.loader.launch.JarLauncher"]
