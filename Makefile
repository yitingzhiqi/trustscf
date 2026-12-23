# TrustSCF command entry point (AGENTS.md section 5).
# Build targets live here; remote dependency targets come from deploy/compose/deps.mk.
# Build requires JDK 25 on PATH (or JAVA_HOME). Maven itself comes from ./mvnw.

MVN ?= ./mvnw
MVN_FLAGS ?= -B -ntp

.DEFAULT_GOAL := help
.PHONY: help verify test-integration dev-run device-sim recon-datagen doc-datagen verify-flink test-integration-flink iot-batch-verify demo-p1 demo-p1-down demo-p2 demo-p2-down demo-p3 demo-p3-down demo-p4 demo-p4-down dependency-scan coverage coverage-badge clean perf-jar perf-image perf-baseline perf-pc2 perf-pc2-down ai-probe rag-eval agent-eval mcp-eval k8s-lint service-image k8s-deps k8s-deploy k8s-smoke k8s-down

help: ## List available targets
	@grep -hE '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-18s %s\n", $$1, $$2}'

verify: ## Compile, unit tests and static checks (no containers, no remote dependencies)
	$(MVN) $(MVN_FLAGS) verify -DskipITs

test-integration: ## Unit + integration tests (*IT, Testcontainers). Run in the remote/CI environment, not on a laptop
	$(MVN) $(MVN_FLAGS) verify

# T609: `make verify` plus the JaCoCo agent, and one aggregate report over services/. Report only, no threshold.
COVERAGE_DIR ?= tools/coverage/target/site/jacoco-aggregate

coverage: ## Same checks as make verify, plus the unit test coverage report in tools/coverage/target/site/jacoco-aggregate
	$(MVN) $(MVN_FLAGS) -Pcoverage verify -DskipITs
	$(MAKE) --no-print-directory coverage-badge

coverage-badge: ## Print the coverage table and draw the badge from the last make coverage run
	tools/coverage/coverage-summary.sh $(COVERAGE_DIR)/jacoco.csv tools/coverage/target/badge/coverage.svg

# T613, ADR-0037: docs/api/<service>.json comes from the controllers through one unit test per service.
# `make verify` runs the same tests in compare mode, so a changed endpoint without this step fails the build.
API_DOC_SERVICES := scf-core ledger reconcile knowledge risk-agent iot-ingest llm-gateway
comma := ,
empty :=
space := $(empty) $(empty)

.PHONY: api-docs
api-docs: ## Regenerate the OpenAPI documents in docs/api from the controllers (no containers)
	$(MVN) $(MVN_FLAGS) -q test -pl $(subst $(space),$(comma),$(addprefix services/,$(API_DOC_SERVICES))) -am \
	  -Dtest=OpenApiDocsTest -Dsurefire.failIfNoSpecifiedTests=false -Dapidoc.update=true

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

# Synthetic reconciliation documents (T107): generate, anchor the originals, inject differences, submit.
# Build it first: ./mvnw -B -ntp -q install -DskipTests -pl tools/recon-datagen -am
recon-datagen: ## Generate, anchor and submit synthetic reconciliation documents, e.g. ARGS="--orders 12 --run" (see tools/recon-datagen/README.md)
	java -jar tools/recon-datagen/target/recon-datagen-0.1.0-SNAPSHOT.jar $(ARGS)

# Synthetic contracts and policies with a fact manifest (T203). Build it first:
#   ./mvnw -B -ntp -q install -DskipTests -pl tools/doc-datagen -am
doc-datagen: ## Generate synthetic contracts and policies, optionally import them into knowledge, e.g. ARGS="--contracts 2 --knowledge-url http://localhost:8083" (see tools/doc-datagen/README.md)
	java -jar tools/doc-datagen/target/doc-datagen-0.1.0-SNAPSHOT.jar $(ARGS)

# P1 end-to-end demo (T109): throwaway dependencies + services, the whole story, two tampering checks.
# Cloud session or a remote host with ~5 GB free, never a laptop. Needs JAVA21_HOME too. See docs/demo/p1.md.
demo-p1: ## Run the P1 end-to-end demo with throwaway dependencies (KEEP=1 leaves it running; see docs/demo/p1.md) (CHAIN=fisco starts a temporary node)
	MVN=$(MVN) JAVA21_HOME=$(JAVA21_HOME) tools/demo/run-p1-demo.sh

demo-p1-down: ## Stop what KEEP=1 make demo-p1 left running and delete its containers
	MVN=$(MVN) tools/demo/run-p1-demo.sh down

# P2 end-to-end demo (T208): throwaway MySQL, SeaweedFS, Elasticsearch and Milvus + ledger and knowledge;
# import, three questions, retrieval debug, one tampered original. Cloud session or a remote host with ~3 GB
# free, never a laptop. Needs TRUSTSCF_DASHSCOPE_API_KEY. See docs/demo/p2.md.
demo-p2: ## Run the P2 document Q&A demo with throwaway dependencies (KEEP=1 leaves it running; see docs/demo/p2.md) (CHAIN=fisco starts a temporary node)
	MVN=$(MVN) tools/demo/run-p2-demo.sh

demo-p2-down: ## Stop what KEEP=1 make demo-p2 left running and delete its containers
	MVN=$(MVN) tools/demo/run-p2-demo.sh down

# P3 end-to-end demo (T307): everything of P1 and P2 plus risk-agent; the agent reviews three financings, a
# funder decides, a planted instruction and an edited audit record are caught. Cloud session or a remote host
# with ~10 GB free, never a laptop. Needs JAVA21_HOME and TRUSTSCF_DASHSCOPE_API_KEY. See docs/demo/p3.md.
demo-p3: ## Run the P3 risk agent demo with throwaway dependencies (KEEP=1 leaves it running; see docs/demo/p3.md) (CHAIN=fisco starts a temporary node)
	MVN=$(MVN) JAVA21_HOME=$(JAVA21_HOME) tools/demo/run-p3-demo.sh

demo-p3-down: ## Stop what KEEP=1 make demo-p3 left running and delete its containers
	MVN=$(MVN) tools/demo/run-p3-demo.sh down

# P4 end-to-end demo (T408): run in a cloud session or remote host with JDK 25, Docker Compose,
# curl, jq and TRUSTSCF_DASHSCOPE_API_KEY (TRUSTSCF_OPENAI_API_KEY optional). See docs/demo/p4.md.
demo-p4: ## Run the P4 gateway demo with throwaway dependencies (KEEP=1 leaves it running)
	MVN=$(MVN) tools/demo/run-p4-demo.sh

demo-p4-down: ## Stop what KEEP=1 make demo-p4 left running and delete its containers and volumes
	tools/demo/run-p4-demo.sh down

# T619: a stand-in vendor and made-up keys, one gateway process, no containers and no real model call.
.PHONY: demo-key-rotation
demo-key-rotation: ## Rotate a vendor key under load without restarting the gateway (fake vendor; see docs/key-rotation.md)
	MVN=$(MVN) tools/demo/run-key-rotation-demo.sh

# T502 observability drill with synthetic upstreams. Use a temporary cloud session or remote host.
.PHONY: obs-drill trace-demo obs-down

obs-drill: ## Run the gateway upstream failure drill and remove the observability stack
	MVN=$(MVN) tools/observability/run-obs.sh drill

trace-demo: ## Trace one Agent request through gateway-edge, risk-agent and llm-gateway into Jaeger (T614)
	MVN=$(MVN) tools/observability/run-obs.sh trace

obs-down: ## Remove observability containers, volumes and network after KEEP=1
	tools/observability/run-obs.sh down

# T503 temporary demo environment lifecycle.
.PHONY: demo-env demo-env-check demo-env-verify-clean

demo-env: ## Run, check and clean up a round of demos, then write a report
	MVN=$(MVN) JAVA21_HOME=$(JAVA21_HOME) tools/demo-env/run-demo-env.sh round

demo-env-check: ## Check the health of demos retained with KEEP=1
	tools/demo-env/run-demo-env.sh check

demo-env-verify-clean: ## Check for demo resources left behind after cleanup
	tools/demo-env/run-demo-env.sh verify-clean

# T601 browser demo (web/, ADR-0031). Needs Node 26 and npm; independent of the Maven build.
.PHONY: web-build web-dev web-static

TRUSTSCF_GATEWAY_URL ?= http://localhost:8080

web-build: ## Build the web demo: npm ci, lint, type check, unit tests, production bundle in web/dist
	cd web && npm ci && npm run lint && npm run typecheck && npm run test && npm run build

web-static: ## Build the static web demo (T607): pages that replay the recorded answers, no backend, into web/dist-static
	cd web && npm ci && npm run lint && npm run typecheck && npm run test && npm run build:static

web-dev: ## Run the web demo dev server on :5173, proxying /api and /auth to TRUSTSCF_GATEWAY_URL
	cd web && npm ci && TRUSTSCF_GATEWAY_URL=$(TRUSTSCF_GATEWAY_URL) npm run dev

# T605 web demo environment: the demo-p3 backend (without its story), gateway-edge with the demo login and the
# built pages on 127.0.0.1:4173. Cloud session or a remote host with ~10 GB free; needs what demo-p3 needs plus
# Node 26. See docs/demo/web.md.
.PHONY: demo-web demo-web-smoke demo-web-down

demo-web: ## Start the backend, gateway-edge (demo login) and the built pages on :4173 and keep them running (see docs/demo/web.md)
	MVN=$(MVN) JAVA21_HOME=$(JAVA21_HOME) tools/demo/run-web-demo.sh up

demo-web-smoke: ## Playwright smoke test of the whole story against a running make demo-web (real Qwen)
	tools/demo/run-web-demo.sh smoke

demo-web-down: ## Stop everything make demo-web started and delete its containers
	MVN=$(MVN) tools/demo/run-web-demo.sh down

# Flink jobs build on JDK 21 (ADR-0003) and have their own Maven build, outside the JDK 25 reactor.
JAVA21_HOME ?= $(JAVA_HOME)
# flink-jobs/ holds the real jobs (T104); the T007 spike still builds with FLINK_POM=spikes/flink-job/pom.xml.
FLINK_POM ?= flink-jobs/pom.xml
FLINK_JOBS_JAR ?= flink-jobs/target/flink-jobs-0.1.0-SNAPSHOT.jar

verify-flink: ## Flink job: compile, unit tests on a local MiniCluster, enforcer (needs JDK 21 in JAVA21_HOME)
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) verify -DskipITs

test-integration-flink: ## Flink job + Kafka/ClickHouse/SeaweedFS integration test (Testcontainers). Remote/CI only
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) verify

# Without an NVD API key the scan reads NVD's public yearly data files instead of the rate-limited API (T609).
NVD_FEED_URL ?= https://nvd.nist.gov/feeds/json/cve/2.0/nvdcve-2.0-{0}.json.gz
DEPENDENCY_SCAN_FLAGS = $(if $(strip $(NVD_API_KEY)),,'-DnvdDatafeedUrl=$(NVD_FEED_URL)')

dependency-scan: ## OWASP Dependency-Check on both builds, fails on CVSS >= 7; NVD_API_KEY is optional
	$(MVN) $(MVN_FLAGS) -Pdependency-scan verify -DskipTests $(DEPENDENCY_SCAN_FLAGS)
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) -Pdependency-scan verify -DskipTests $(DEPENDENCY_SCAN_FLAGS)

# Recompute one IoT batch window from its original in S3 and compare with the root on chain (T104).
# Needs TRUSTSCF_ENV, S3_* and TRUSTSCF_LEDGER_URL in the environment; build the jar first (make verify-flink).
iot-batch-verify: ## Verify an IoT batch window against the chain, e.g. ARGS="--batch BATCH-00000 --window 20261209T0800Z"
	$(JAVA21_HOME)/bin/java -cp "$(FLINK_JOBS_JAR):$(dir $(FLINK_JOBS_JAR))verifier-lib/*" io.github.yitingzhiqi.trustscf.flink.iot.VerifyBatchTool $(ARGS)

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

perf-pc2: ## Run PC-2 baseline on a remote Docker host only (S=s1|s2|s3|s4|all; optional SMOKE, SKIP_BUILD, KEEP)
	tools/perf/pc2/run-pc2.sh $(S)

perf-pc2-down: ## Remove PC-2 containers, volumes and networks on the remote Docker host (S=s1|s2|s3|s4|all)
	tools/perf/pc2/run-pc2.sh $(S) down

# Connectivity and latency to the model vendors (T201, ADR-0007). Runs anywhere with bash and curl;
# keys come from the environment or ARGS="--env-file <path>" and are never printed.
ai-probe: ## Time DashScope/Anthropic reachability and tiny model calls, e.g. ARGS="--rounds 5 --env-file .env"
	tools/ai-probe/probe.sh $(ARGS)

# RAG evaluation (T207). Needs a running knowledge with the doc-datagen documents imported. Build it first:
#   ./mvnw -B -ntp -q install -DskipTests -pl tools/rag-eval -am
# Rules only by default; --judge openai also grades with another vendor's model (TRUSTSCF_OPENAI_API_KEY).
rag-eval: ## Evaluate knowledge question answering, e.g. ARGS="--manifest target/doc-datagen/manifest.json --judge openai" (see tools/rag-eval/README.md)
	java -jar tools/rag-eval/target/rag-eval-0.1.0-SNAPSHOT.jar $(ARGS)

# Search index of knowledge (T617, ADR-0041): build one with the current rules next to the running one, switch, roll back.
# KNOWLEDGE_URL (default http://localhost:8083) and, through the gateway, TRUSTSCF_OPERATOR_TOKEN. Embeds every document again.
.PHONY: index-status index-rebuild index-rollback index-drop
index-status: ## Show the knowledge search indexes, their settings and progress (see docs/knowledge/index-rebuild.md)
	@tools/knowledge-index/index.sh status

index-rebuild: ## Rebuild the knowledge search index with the current rules, then switch to it (ARGS="--no-switch" only builds; costs embedding tokens)
	@tools/knowledge-index/index.sh rebuild $(ARGS)

index-rollback: ## Switch searches back to the previous knowledge index
	@tools/knowledge-index/index.sh rollback

index-drop: ## Delete the standby knowledge index (the previous one, or an unfinished rebuild)
	@tools/knowledge-index/index.sh drop

# T306 live evaluation. Compile the reactor, then run only the opt-in Failsafe test.
agent-eval: ## Run live risk-agent evaluation, e.g. ARGS="--models qwen,deepseek,openai --repeat 3"
	$(MVN) $(MVN_FLAGS) -pl services/risk-agent -am verify -Dtest='!*' -Dsurefire.failIfNoSpecifiedTests=false \
	  -Dit.test=AgentEvalIT -Dfailsafe.failIfNoSpecifiedTests=false -Dtrustscf.ai.live=true \
	  -Dtrustscf.agent-eval.root="$(CURDIR)" -Dtrustscf.agent-eval.args="$(ARGS)"

# T627 live evaluation, opt-in like agent-eval.
mcp-eval: ## Measure how well models pick the MCP tools, e.g. MODELS=qwen,deepseek REPEAT=3 TASKS=S01,CHAIN (costs tokens)
	$(MVN) $(MVN_FLAGS) -pl services/mcp-server -am verify -Dtest='!*' -Dsurefire.failIfNoSpecifiedTests=false \
	  -Dit.test=McpToolChoiceIT -Dfailsafe.failIfNoSpecifiedTests=false -Dtrustscf.ai.live=true \
	  -Dtrustscf.mcp-eval.models="$(MODELS)" -Dtrustscf.mcp-eval.tasks="$(TASKS)" \
	  -Dtrustscf.mcp-eval.repeat="$(REPEAT)" -Dtrustscf.mcp-eval.out="$(or $(OUT),$(CURDIR)/target/mcp-eval)"

# ---- Kubernetes (T010, docs/k8s-deploy.md) ----
# Everything but k8s-lint and service-image acts on the current kubectl context: the remote k3s or a throwaway
# one in a cloud session, never a cluster on a laptop (AGENTS.md 5.1).
HELM ?= helm
CHART := deploy/helm/trustscf-service
TAG ?= dev
SERVICE_RUNTIME_IMAGE ?= eclipse-temurin:25.0.5.1_2-jre-noble

k8s-lint: ## Lint and render the Helm chart with every service's values (needs Helm 4, no cluster)
	HELM="$(HELM)" deploy/k8s/lint.sh

service-image: ## Package the built jar of services/$(S) into trustscf/$(S):$(TAG) (Docker host; build the jar first)
	docker build -f deploy/docker/spring-boot-service.Dockerfile --build-arg JAR=$(S)-0.1.0-SNAPSHOT.jar \
	  --build-arg RUNTIME_IMAGE=$(SERVICE_RUNTIME_IMAGE) -t trustscf/$(S):$(TAG) services/$(S)/target

k8s-deps: ## Create the trustscf-dev namespace, its secrets, MySQL, Redis and Kafka on the current cluster
	deploy/k8s/deps.sh up

k8s-deploy: ## Deploy services/$(S) with image tag $(TAG): Helm upgrade, smoke test, rollback on failure
	HELM="$(HELM)" deploy/k8s/deploy-service.sh $(S) $(TAG)

k8s-smoke: ## One order through gateway-edge, scf-core and ledger on the current cluster
	deploy/k8s/smoke.sh

k8s-down: ## DELETE the trustscf-dev namespace with all its services, secrets and data
	deploy/k8s/deps.sh down

clean: ## Remove build output
	$(MVN) $(MVN_FLAGS) clean
	JAVA_HOME=$(JAVA21_HOME) $(MVN) $(MVN_FLAGS) -f $(FLINK_POM) clean

include deploy/compose/deps.mk
