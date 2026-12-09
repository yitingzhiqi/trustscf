# Remote dev dependencies (T005). Included from the root Makefile.
# On the dev host these run as root through `sudo trustscf-deps <target>`, inside
# the root-owned checkout of main (/opt/trustscf/deploy):
# compose.yml bind-mounts config files by relative path, so the files must be
# on the same machine as the Docker daemon.

ENV_FILE ?= .env
COMPOSE ?= docker compose --env-file $(ENV_FILE) -f deploy/compose/compose.yml

.PHONY: env up-base up-data down ps logs deps-config backup mysql-accounts

env: ## Create .env with random secrets (remote host, once)
	deploy/remote/gen-env.sh

up-base: ## Start base dependencies: MySQL, Redis, SeaweedFS, Kafka, Nacos, EMQX (waits for healthy)
	$(COMPOSE) --profile base up -d --wait --wait-timeout 300

up-data: ## Start data dependencies: ClickHouse, Elasticsearch, Milvus (needs a bigger host)
	$(COMPOSE) --profile data up -d --wait --wait-timeout 300

down: ## Stop all dependency containers (data volumes are kept)
	$(COMPOSE) --profile base --profile data down

ps: ## Show dependency containers and health
	$(COMPOSE) --profile base --profile data ps

logs: ## Tail logs, e.g. make logs S=kafka
	$(COMPOSE) --profile base --profile data logs -f --tail 100 $(S)

deps-config: ## Validate compose.yml (ENV_FILE=.env by default; CI uses ENV_FILE=.env.example)
	$(COMPOSE) --profile base --profile data config -q

mysql-accounts: ## Create or update the per-service MySQL accounts on the running MySQL (idempotent)
	$(COMPOSE) --profile base exec -T mysql bash /docker-entrypoint-initdb.d/02-service-accounts.sh

backup: ## Back up MySQL and SeaweedFS data to /opt/trustscf/backup now
	deploy/remote/backup.sh
