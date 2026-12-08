# TrustSCF command entry point (AGENTS.md section 5).
# Build targets (verify, test-integration) are added by T003; keep this file as a
# thin list of includes so tasks touching it do not collide.

.DEFAULT_GOAL := help
.PHONY: help

help: ## List available targets
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-14s %s\n", $$1, $$2}'

include deploy/compose/deps.mk
