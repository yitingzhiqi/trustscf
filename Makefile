# TrustSCF command entry point (AGENTS.md section 5).
# Build targets live here; remote dependency targets come from deploy/compose/deps.mk.
# Build requires JDK 25 on PATH (or JAVA_HOME). Maven itself comes from ./mvnw.

MVN ?= ./mvnw
MVN_FLAGS ?= -B -ntp

.DEFAULT_GOAL := help
.PHONY: help verify test-integration clean

help: ## List available targets
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-18s %s\n", $$1, $$2}'

verify: ## Compile, unit tests and static checks (no containers, no remote dependencies)
	$(MVN) $(MVN_FLAGS) verify -DskipITs

test-integration: ## Unit + integration tests (*IT, Testcontainers). Run in the remote/CI environment, not on a laptop
	$(MVN) $(MVN_FLAGS) verify

clean: ## Remove build output
	$(MVN) $(MVN_FLAGS) clean

include deploy/compose/deps.mk
