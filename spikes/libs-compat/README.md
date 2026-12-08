# libs-compat spike (T004)

One-off verification that the business libraries work on the [ADR-001](../../docs/adr/0001-build-tool-and-version-matrix.md)
matrix (JDK 25, Spring Boot 4.0.10). Services must never depend on anything here.

## Result

All compatible. No library had to be replaced.

| Library | Version (managed by) | Integration test | Covers |
|---|---|---|---|
| MyBatis-Plus | 3.5.19, `mybatis-plus-spring-boot4-starter` (root POM BOM) | `MyBatisPlusFlywayIT` | insert/select, unique-key violation → `DuplicateKeyException`, optimistic lock rejects stale update, pagination interceptor, logical delete |
| Flyway | 11.14.1 + `flyway-mysql` (Boot) | `MyBatisPlusFlywayIT` | migration applied on MySQL 8.4 |
| MySQL Connector/J | 26.10.0 (Boot) | `MyBatisPlusFlywayIT` | against `mysql:8.4` |
| Redis client | Lettuce 6.8.2, Spring Data Redis 4.0.9 (Boot) | `RedisIT` | round trip (UTF-8), idempotency key with TTL, owner-checked lock released by Lua |
| Kafka client | kafka-clients 4.1.2, Spring Kafka 4.0.9 (Boot) | `KafkaIT` | JSON (Jackson 3) event round trip, idempotent producer, duplicate delivery processed once |

## Findings worth knowing

- `mybatis-plus-spring-boot4-starter` 3.5.19 is built against Boot 4.1.0; it runs on Boot 4.0.10 (tests pass). The
  enforcer upper-bound rule exempts the two Boot modules it pulls (see root `pom.xml`).
- Since MyBatis-Plus 3.5.9 the pagination interceptor is in a separate `mybatis-plus-jsqlparser` module.
- Boot 4's `spring-boot-starter-kafka` does not include Jackson. Without `spring-boot-starter-jackson`,
  `JacksonJsonSerializer` fails at startup with `NoClassDefFoundError: tools/jackson/core/type/TypeReference`.
- Flyway 11.14.1 logs "MySQL 8.4 is newer than the version Flyway has been verified with (8.1)". It works; see the
  open question in the PR about the MySQL version on the remote host.
- MySQL 8.4 warns on integer display widths such as `TINYINT(1)`; migrations use plain `TINYINT`.

## Run

Needs Docker; run on the remote/CI host, never on a laptop (AGENTS.md 5.1):

```bash
make test-integration                                   # whole repository
./mvnw -pl spikes/libs-compat verify                    # this module only
```

Images (same versions as the remote compose, T005): `mysql:8.4.13`, `redis:8.4.9-alpine`, `apache/kafka:4.3.2`. Where Docker Hub is slow or rate-limited, point Testcontainers
at a mirror in `~/.testcontainers.properties` (not committed), for example `hub.image.name.prefix=mirror.gcr.io/` or
an Alibaba Cloud ACR mirror.
