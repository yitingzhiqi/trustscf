# TrustSCF command entry point (AGENTS.md section 5).
# Build targets live here; remote dependency targets come from deploy/compose/deps.mk.
# Build requires JDK 25 on PATH (or JAVA_HOME). Maven itself comes from ./mvnw.

MVN ?= ./mvnw
MVN_FLAGS ?= -B -ntp

.DEFAULT_GOAL := help
.PHONY: help verify test-integration clean perf-jar perf-image perf-baseline

help: ## List available targets
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-18s %s\n", $$1, $$2}'

verify: ## Compile, unit tests and static checks (no containers, no remote dependencies)
	$(MVN) $(MVN_FLAGS) verify -DskipITs

test-integration: ## Unit + integration tests (*IT, Testcontainers). Run in the remote/CI environment, not on a laptop
	$(MVN) $(MVN_FLAGS) verify

# ---- Performance baseline (T012, tools/perf/README.md) ----
PERF_MODULE ?= spikes/version-matrix/vm-web
PERF_JAR ?= vm-web-0.1.0-SNAPSHOT.jar
PERF_IMAGE ?= trustscf/vm-web:perf
PERF_RUNTIME_IMAGE ?= eclipse-temurin:25.0.5.1_2-jre-noble

perf-jar: ## Build the jar of the service under test (needs JDK 25; run where Maven works)
	$(MVN) $(MVN_FLAGS) -pl $(PERF_MODULE) -am package -DskipTests

perf-image: ## Package that jar into the shared runtime image (Docker host; jar must exist in PERF_MODULE/target)
	docker build -f deploy/docker/spring-boot-service.Dockerfile --build-arg JAR=$(PERF_JAR) \
	  --build-arg RUNTIME_IMAGE=$(PERF_RUNTIME_IMAGE) -t $(PERF_IMAGE) $(PERF_MODULE)/target

perf-baseline: ## k6 baseline against PERF_IMAGE on this Docker host (remote host only; params in tools/perf/README.md)
	IMAGE=$(PERF_IMAGE) tools/perf/run-docker-baseline.sh

clean: ## Remove build output
	$(MVN) $(MVN_FLAGS) clean

include deploy/compose/deps.mk
