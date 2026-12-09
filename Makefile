# TrustSCF command entry point (AGENTS.md section 5).
# Build targets live here; remote dependency targets come from deploy/compose/deps.mk.
# Build requires JDK 25 on PATH (or JAVA_HOME). Maven itself comes from ./mvnw.

MVN ?= ./mvnw
MVN_FLAGS ?= -B -ntp

.DEFAULT_GOAL := help
.PHONY: help verify test-integration dev-run device-sim verify-flink test-integration-flink clean

help: ## List available targets
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-18s %s\n", $$1, $$2}'

verify: ## Compile, unit tests and static checks (no containers, no remote dependencies)
	$(MVN) $(MVN_FLAGS) verify -DskipITs

test-integration: ## Unit + integration tests (*IT, Testcontainers). Run in the remote/CI environment, not on a laptop
	$(MVN) $(MVN_FLAGS) verify

# Start one service with throwaway dependencies (Testcontainers) for debugging. Cloud session or
# remote host only, never a laptop (AGENTS.md 5.1). See docs/cloud-debugging.md.
S ?= demo-service

dev-run: ## Run services/$(S) with its throwaway dependency containers (cloud session or remote host only)
	$(MVN) $(MVN_FLAGS) -q install -DskipTests -pl services/$(S) -am
	$(MVN) $(MVN_FLAGS) -pl services/$(S) spring-boot:test-run

# Synthetic cold-chain devices publishing signed telemetry over MQTT (T103). Build it first:
#   ./mvnw -B -ntp -q install -DskipTests -pl tools/device-sim -am
ARGS ?=

device-sim: ## Run the MQTT device simulator, e.g. ARGS="--devices 20 --interval 1s" (see tools/device-sim/README.md)
	java -jar tools/device-sim/target/device-sim-0.1.0-SNAPSHOT.jar $(ARGS)

# Flink jobs build on JDK 21 (ADR-0003) and have their own Maven build, outside the JDK 25 reactor.
JAVA21_HOME ?= $(JAVA_HOME)
FLINK_POM ?= spikes/flink-job/pom.xml

verify-flink: ## Flink job: compile, unit tests on a local MiniCluster, enforcer (needs JDK 21 in JAVA21_HOME)
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) verify -DskipITs

test-integration-flink: ## Flink job + Kafka/ClickHouse integration test (Testcontainers). Remote/CI only
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) verify

clean: ## Remove build output
	$(MVN) $(MVN_FLAGS) clean
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) clean

include deploy/compose/deps.mk
