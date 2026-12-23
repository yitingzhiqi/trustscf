# LLM gateway

An internal Spring MVC service that forwards OpenAI-compatible requests. Send a JSON object
with `model` set to `<provider>/<model-name>`, such as `qwen/qwen-plus`, and an
`X-Caller-Id` matching `[A-Za-z0-9:._-]{1,64}`.

| POST endpoint | Providers | Upstream path |
|---|---|---|
| `/v1/chat/completions` | Qwen, DeepSeek, OpenAI | Qwen and DeepSeek use `/chat/completions`. OpenAI defaults to `/responses`. |
| `/v1/embeddings` | Qwen, OpenAI | `/embeddings` |
| `/v1/reranks` | Qwen; a chat model when Qwen fails | `/reranks` (on the Qwen rerank base URL) |

The gateway strips the provider prefix and translates provider-specific fields when
chat switches providers. It uses its own vendor key and drops the client's authorization
and caller ID before forwarding. For responses within the body limit, the gateway
preserves upstream status, body, and Content-Type, with Retry-After included for 429.
Successful OpenAI Responses calls return a converted JSON body. Tool execution stays
in the calling service.

## Streaming

Chat accepts `stream: true` and answers with OpenAI-style chunks as the vendor writes them
([ADR-0046](../../docs/adr/0046-streaming-answers.md)). Other endpoints reject it.

- Nothing is sent before the vendor's first chunk, so failures up to then fall back or
  return an HTTP error as usual. A later failure ends the stream with
  `data: {"error":{...}}` and no `data: [DONE]`, without fallback.
- The gateway always asks the vendor for usage. It bills and charges the quota from the
  last chunk and passes usage on only with `stream_options.include_usage`. If the stream
  breaks off, the usage row has status 502, a null cost and `usageMissing`.
- When the caller disconnects, the gateway still reads the answer to its end, so that it
  is billed and cached correctly.
- A placeholder split over several chunks is held back until it can be restored.
- Streamed and whole answers share cache entries. A hit is replayed as chunks.
- Answers through the OpenAI Responses API arrive in one piece.
- `read-timeout` and `max-response-body` limit the whole stream.

The request log adds `stream`, `firstChunkMs` and `callerGone`.

## Configuration

Run `make dev-run S=llm-gateway` from the repository root with JDK 25. The service needs no
database or Redis. Set the vendor keys in its environment before calling an upstream.

| Under `trustscf.llm-gateway` | Environment variable | Default |
|---|---|---|
| `qwen.base-url` | `TRUSTSCF_LLM_GATEWAY_QWEN_BASE_URL` | `https://dashscope.aliyuncs.com/compatible-mode/v1` |
| `qwen.rerank-base-url` | `TRUSTSCF_LLM_GATEWAY_QWEN_RERANK_BASE_URL` | `https://dashscope.aliyuncs.com/compatible-api/v1` |
| `qwen.api-key` | `TRUSTSCF_DASHSCOPE_API_KEY` | Empty |
| `deepseek.base-url` | `TRUSTSCF_LLM_GATEWAY_DEEPSEEK_BASE_URL` | `https://api.deepseek.com` |
| `deepseek.api-key` | `TRUSTSCF_DEEPSEEK_API_KEY` | Empty |
| `openai.base-url` | `TRUSTSCF_LLM_GATEWAY_OPENAI_BASE_URL` | `https://api.openai.com/v1` |
| `openai.api-key` | `TRUSTSCF_OPENAI_API_KEY` | Empty |
| `key-directory` | `TRUSTSCF_LLM_GATEWAY_KEY_DIRECTORY` | Empty, keys come from the variables above only |
| `openai.chat-api` | `TRUSTSCF_LLM_GATEWAY_OPENAI_CHAT_API` | `responses` |
| `connect-timeout` | `TRUSTSCF_LLM_GATEWAY_CONNECT_TIMEOUT` | 5 s |
| `read-timeout` | `TRUSTSCF_LLM_GATEWAY_READ_TIMEOUT` | 120 s<br>`read-timeout` 是每次尝试从发出请求到读完响应体的总时限（JDK HttpClient + Spring TimeoutHandler）；若上游已返回响应头、在响应体阶段超时，网关返回 502 `upstream_io` 而不是 504。 |
| `max-request-body` | `TRUSTSCF_LLM_GATEWAY_MAX_REQUEST_BODY` | 2 MiB |
| `max-response-body` | `TRUSTSCF_LLM_GATEWAY_MAX_RESPONSE_BODY` | 16 MiB |
| `routes-enabled` | `TRUSTSCF_LLM_GATEWAY_ROUTES_ENABLED` | `true` |
| `circuit-breaker.sliding-window-size` | `TRUSTSCF_LLM_GATEWAY_CIRCUIT_BREAKER_SLIDING_WINDOW_SIZE` | 20 calls |
| `circuit-breaker.minimum-number-of-calls` | `TRUSTSCF_LLM_GATEWAY_CIRCUIT_BREAKER_MINIMUM_NUMBER_OF_CALLS` | 10 calls |
| `circuit-breaker.failure-rate-threshold` | `TRUSTSCF_LLM_GATEWAY_CIRCUIT_BREAKER_FAILURE_RATE_THRESHOLD` | 50% |
| `circuit-breaker.wait-duration-in-open-state` | `TRUSTSCF_LLM_GATEWAY_CIRCUIT_BREAKER_WAIT_DURATION_IN_OPEN_STATE` | 30 s |
| `circuit-breaker.permitted-number-of-calls-in-half-open-state` | `TRUSTSCF_LLM_GATEWAY_CIRCUIT_BREAKER_PERMITTED_NUMBER_OF_CALLS_IN_HALF_OPEN_STATE` | 3 calls |

### Vendor key files

With `key-directory` set, the gateway looks there for files named `TRUSTSCF_DASHSCOPE_API_KEY`,
`TRUSTSCF_DEEPSEEK_API_KEY` and `TRUSTSCF_OPENAI_API_KEY`. A file takes precedence over the variable of the
same name and is read again on every upstream attempt, so replacing it rotates the key without a restart. A
vendor without a file, or with an empty one, uses its variable. Once a file has been used, a missing, empty or
malformed file is ignored and the last good key stays in use. A directory that does not exist, or a malformed
file at startup, fails startup.

The log records `provider_key_loaded` with the first 8 hex digits of the key's SHA-256, and
`provider_key_ignored` with a `reason`. The steps are in [key-rotation.md](../../docs/key-rotation.md) and the
reasoning is in [ADR-0043](../../docs/adr/0043-model-key-rotation.md). `make demo-key-rotation` shows it.

On a service already using `ModelClient`, set `TRUSTSCF_AI_GATEWAY_ENABLED=true` and
`TRUSTSCF_AI_GATEWAY_URL=http://llm-gateway:8080` (the root URL). Set
`TRUSTSCF_AI_GATEWAY_CALLER_ID` to override the service's `spring.application.name`.
The equivalent properties under `trustscf.ai.gateway` are `enabled`, `base-url`, and
`caller-id`. Vendor keys are needed only on the gateway for these calls.

## Chat routing

```yaml
trustscf:
  llm-gateway:
    routes:
      - callers: [risk-agent]
        model: qwen/*
        primary: qwen/qwen-plus
        fallbacks: [deepseek/deepseek-flash]
```

The first matching rule wins. Omit `callers` or use an empty list to match any caller.
An explicit caller must match `X-Caller-Id` exactly. The required `model` accepts a
qualified model, `provider/*`, or `"*"`. Provider names are case-insensitive and
model names are case-sensitive. Omit `primary` to use the requested model. List up
to two fallbacks in priority order. The gateway removes duplicate qualified targets
and reports invalid rules with their zero-based index at startup.

The default rule matches `qwen/*` for all callers and falls back to `deepseek/deepseek-flash`.
Without a matching rule, the gateway only attempts the requested model. Set
`TRUSTSCF_LLM_GATEWAY_ROUTES_ENABLED=false` to disable routing and fallback. Every
provider and endpoint pair still has its own circuit breaker, such as `qwen:chat`
or `qwen:embeddings`. Embeddings always use the requested model.

Reranks have their own fallback ([ADR-0047](../../docs/adr/0047-embedding-and-rerank-backup.md)): when Qwen fails or
takes longer than `rerank.primary-timeout` (4s), the chat model in `TRUSTSCF_LLM_GATEWAY_RERANK_FALLBACK`
(default `deepseek/deepseek-flash`, empty turns it off) scores every document and the answer is converted to a rerank
reply. `X-Gateway-Served-Model` names the model; its scores order the documents but are not on Qwen's scale.
Embeddings never fall back, because vectors of different models cannot be compared. While their circuit is open the
503 carries `X-Should-Retry: false`, so that OpenAI SDKs do not sleep for `Retry-After`.

For chat, the gateway moves to the next target on 429, 5xx, connection or read
failure, timeout, open circuit, a missing provider key, or a 4xx that says the account is in arrears
(`Arrearage`). Other 4xx responses and
oversized upstream bodies end the request. Each target receives at most one attempt.
When exhausted, the last actual attempt determines the result. For cross-provider
targets, including a rerouted primary, the gateway rebuilds from the original JSON and
translates thinking and token-limit fields before any OpenAI Responses conversion.
It also drops `seed`, and for OpenAI targets `temperature` and `top_p`, which reasoning
models reject (ADR-0035).

## OpenAI Responses API

Each actual OpenAI chat attempt uses `POST /responses` after routing rewrites its
target model and provider-specific fields. Callers continue to use
`POST /v1/chat/completions` and receive a Chat Completions response. This supports
function tools together with `reasoning_effort` on `gpt-5.5`.

| Chat Completions | Responses API |
|---|---|
| `messages` | Ordered `input` items for text, function calls, and tool outputs |
| `tools`, `tool_choice`, `parallel_tool_calls` | Function definitions and choices are flattened. Omitted function `strict` becomes `false`. |
| `reasoning_effort`, `max_completion_tokens` or `max_tokens` | `reasoning.effort` and `max_output_tokens` |
| `response_format` | `text.format` for JSON object or schema |
| `temperature`, `top_p`, `user` | Passed through |
| `stream`, `stream_options`, `n:1`, `store` | Dropped. A streamed request is fetched whole and sent on in one piece. Each request sets `store:false`. |
| `choices[0]` and `usage` | Built from Responses output items, finish status, and token counts |

Unsupported request parameters, roles, parts, and tool types produce HTTP 400
`unsupported_parameter` before contacting that upstream. An HTTP 2xx response with
an invalid JSON object or `status=failed` produces HTTP 502 `upstream_invalid_response`
without failover. Upstream non-2xx bodies pass through unchanged and remain subject
to the existing failover rules.

Set `TRUSTSCF_LLM_GATEWAY_OPENAI_CHAT_API=chat-completions` to restore the original
upstream path and request shape. Invalid values fail startup. Production defaults
to `responses` in `application.yml`. The legacy Java constructor retains
`chat-completions` for existing test fixtures.

## Caller rate limits and daily quotas

Chat, embeddings, and rerank share the same counters for each `X-Caller-Id`. The
gateway checks the limits after local validation and before routing. It charges
tokens from the final 2xx response using `usage.total_tokens`, then
`prompt_tokens + completion_tokens` if the total is missing. Missing values
contribute zero. Tokens belong to the UTC day captured at the check, even if
the response arrives after midnight.

```yaml
trustscf:
  llm-gateway:
    rate-limit:
      enabled: true
      key-prefix: trustscf:llm-gateway
      defaults:
        requests-per-minute: 60
        tokens-per-day: 2000000
      callers:
        risk-agent:
          requests-per-minute: 120
        "[Risk.Agent:v1]":
          tokens-per-day: 500000
```

Caller IDs match exactly, including case. Use quoted bracket notation for
map keys containing characters such as dots or colons so Spring preserves
the full ID. Omitted per-caller settings inherit the defaults. Limits
must be positive integers, and configuration errors fail startup.

| Environment variable | Default |
|---|---|
| `TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_ENABLED` | `true` |
| `TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_KEY_PREFIX` | `trustscf:llm-gateway` |
| `TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_RPM` | `60` |
| `TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_TOKENS_PER_DAY` | `2000000` |
| `TRUSTSCF_LLM_GATEWAY_REDIS_TIMEOUT` | `500ms` |

Set the connection with Spring Boot's `SPRING_DATA_REDIS_*` variables. Replicas
share Redis and the key prefix. The fixed windows use these keys:

| Key | TTL from first write |
|---|---|
| `<prefix>:rl:req:<callerId>:<epochMinute>` | 120 seconds |
| `<prefix>:rl:tok:<callerId>:<yyyyMMdd>` | 2 days |

When disabled, the gateway skips Redis and forwards as in T402. When Redis
fails, the gateway keeps forwarding and logs a structured warning with
`event=rate_limit_unavailable`, `phase=check` or `phase=charge`, and the exception
class. Redis is excluded from gateway health and readiness checks.

Local throttling returns HTTP 429 with `type=rate_limit_error` and
`rate_limited` or `quota_exceeded`. These responses skip T402 fallback.
`Retry-After` gives the seconds until the next minute or UTC midnight,
respectively, rounded up. The following headers appear only on those local
429 responses:

- `X-RateLimit-Limit-Requests` gives the caller's configured RPM.
- `X-RateLimit-Remaining-Requests` gives the remaining requests in the
  current minute, with a minimum of 0. A quota rejection leaves the minute
  count unchanged.
- `X-RateLimit-Remaining-Tokens` gives the remaining tokens for the current
  UTC day, with a minimum of 0. A request-rate rejection reports the remaining
  token balance at the time of the check.

The request log adds `rateLimit` (`allowed`, `rate_limited`,
`quota_exceeded`, `unavailable`, or `disabled`), `chargedTokens`, and
`usageMissing`. The latter is true on a 2xx without a usable usage count.
A failed charge keeps the admission decision and reports zero charged tokens
alongside the separate charge warning.

## Request metadata

`X-Gateway-Attempts` counts upstream attempts, including failed connections. A target
skipped for a missing key or open circuit adds zero. `X-Gateway-Served-Model` identifies
the target that determines the result, in `provider/model` form. Rejected requests
such as invalid JSON, an invalid caller, a stream on an endpoint without one, or a request exceeding
the body limit carry attempts `0` and omit the served-model header.

The request INFO log includes the original `provider` and `model`, final
`servedProvider` and `servedModel`, the number of `attempts` and the ordered
`fallbackReasons`. A circuit-state change logs WARN with `breaker`, `from` and `to`.

## Gateway errors

The gateway's own errors use `{"error":{"message":"...","type":"...","code":"..."}}`.

| HTTP status | Code | Condition |
|---|---|---|
| 401 | `invalid_caller_id` | Missing or invalid `X-Caller-Id` |
| 400 | `invalid_json`, `invalid_model` | Body is not a JSON object or model is missing or malformed |
| 400 | `unknown_provider`, `provider_unsupported` | Unknown provider, unsupported endpoint for that provider, or Claude |
| 400 | `stream_unsupported` | `stream: true` on embeddings or reranks |
| 413 | `body_too_large` | Request body exceeds the limit |
| 429 | `rate_limited` | Caller's request limit for this minute is exceeded |
| 429 | `quota_exceeded` | Caller's token quota for this UTC day is exhausted |
| 503 | `provider_unavailable` | No attempt was sent and at least one key was missing. The served-model header identifies the last target missing a key. |
| 503 | `circuit_open` | No attempt was sent and every candidate was blocked by an open circuit. The served-model header identifies the last candidate. `Retry-After` is the configured open wait in seconds, rounded up. |
| 502 | `upstream_io` | Upstream connection or read failed |
| 502 | `upstream_body_too_large` | Upstream body exceeds the limit |
| 504 | `upstream_timeout` | Upstream connection or read timed out |

## 缓存

The Redis response cache is shared across gateway replicas. Embeddings and reranks
are eligible. Chat completions are eligible when `temperature` is numeric zero and
`n` is absent or numeric one. Either `Cache-Control: no-cache` or `no-store` bypasses
both reads and writes. Validation and caller rate limits run before cache lookup.

Keys have the form `<key-prefix>:cache:<chat|embeddings|reranks>:<caller-id>:<sha256hex>`.
The digest covers `v1\n` followed by compact JSON from the client request, before
routing rewrites the model. Object keys are sorted recursively and arrays keep their
order. Strings are compared after decoding escapes. Numbers use plain decimal
notation with trailing zeros removed. `stream` and `stream_options` are left out. Redis stores only the hash and caller
namespace in the key. The value contains the status, content type, served model,
base64 response bytes and creation time.

Only direct 2xx responses within the size limit are written, after token accounting.
Each entry expires automatically. Hits return the stored bytes and content type,
set `X-Gateway-Served-Model` from the entry and report `X-Gateway-Attempts: 0`. A hit
counts towards the request rate limit and charges zero tokens. The request INFO log
still includes token usage available in the stored response.

`X-Gateway-Cache` and the INFO field `cache` report `hit`, `semantic_hit`, `miss`, `skip`, `bypass`,
`disabled` or `unavailable`. Responses carry this header once cache handling
begins, including upstream errors reported by the gateway (502, 503 or 504).
Validation failures (400, 401 or 413) and rate-limit rejections (429) omit it.
Oversized cache entries report `too_large` in the log and `miss` in the response header. Redis errors
fail open and emit a `cache_unavailable` WARN with `phase` and the exception class.
Invalid entries are removed. An eligible upstream response can refill the cache
while the current request still reports `unavailable`.

| Environment variable | Default |
|---|---|
| `TRUSTSCF_LLM_GATEWAY_CACHE_ENABLED` | `true` |
| `TRUSTSCF_LLM_GATEWAY_CACHE_KEY_PREFIX` | `trustscf:llm-gateway` |
| `TRUSTSCF_LLM_GATEWAY_CACHE_CHAT_TTL` | `24h` |
| `TRUSTSCF_LLM_GATEWAY_CACHE_EMBEDDING_TTL` | `7d` |
| `TRUSTSCF_LLM_GATEWAY_CACHE_MAX_ENTRY_SIZE` | `1MB` |

Both TTLs must be positive. The entry size limit must be positive and at most
`max-response-body`. The cache uses the existing Redis timeout and can be disabled
independently of caller rate limiting.

### Same question in other words

Off by default ([ADR-0049](../../docs/adr/0049-semantic-cache.md)). For the callers in
`TRUSTSCF_LLM_GATEWAY_CACHE_SEMANTIC_CALLERS`, a cacheable chat request that misses the exact
cache may reuse the answer to an earlier question that asks the same thing:

1. Everything except the question must be identical: model, parameters and all messages. The
   question is what stands in `<问题>…</问题>` at the end of the last user message, or that whole
   message without such a tag.
2. The embedding model finds the closest earlier question in that context, at least
   `MIN_SIMILARITY` alike (cosine) and with the same numbers, codes and Latin words.
3. The judge model must answer that both ask exactly the same. Anything else is a miss.

A hit reports `X-Gateway-Cache: semantic_hit`. The first question in a context adds no latency;
later ones wait for one embedding and at most one judge call, each limited by `TIMEOUT`. Failures
are misses. Both calls are billed to the caller as rows with `cache = semantic_check` and count
towards its token quota. Requests with tools, redacted identifiers, a non-text question or one longer than
`MAX_QUESTION_LENGTH` do not take part.

Turn it on for callers whose prompt is fixed, such as an FAQ. Retrieval that orders passages by the
question, as `knowledge` does, almost never repeats a context. Questions of listed callers are
stored in Redis as plain text for the chat TTL, and are sent to both models.

| Environment variable (`TRUSTSCF_LLM_GATEWAY_CACHE_SEMANTIC_…`) | Default |
|---|---|
| `CALLERS` | Empty: off |
| `EMBEDDING_MODEL` (Qwen or OpenAI) | `qwen/text-embedding-v4` |
| `JUDGE_MODEL` (Qwen or DeepSeek) | `deepseek/deepseek-flash` |
| `MIN_SIMILARITY` | `0.8` |
| `TIMEOUT` | `2s` |
| `MAX_ENTRIES` per context | `200` |
| `MAX_QUESTION_LENGTH` | `300` |
| `QUESTION_TAG` | `问题` |

Needs Redis 8 or later (vector sets). The log line `event=semantic_cache` gives `result` (`hit`,
`different`, `no_candidate`, `new_context` or `unavailable`) and `similarity`, never the questions.

## 脱敏

Before routing `/v1/chat/completions`, the gateway replaces supported identifiers in:

- message `content` (string, `text` and `refusal` parts), `reasoning_content` and `refusal`
- tool-call `arguments`, including the older `function_call`
- the top-level `user`, and every string in `tools` and `response_format` except `name`

Names, ids, image parts and other fields such as `metadata` keep their original values.
Embeddings and reranks continue to use the original text.

| Type | Detection |
|---|---|
| `PHONE` | Mainland China mobile number, also as `139 0000 0001` or `139-0000-0001`, optionally prefixed by `+86`, `0086` or `86` |
| `ID_CARD` | 18-character Chinese resident ID, also grouped 6-8-4, with a valid birth date and GB 11643 check digit |
| `CREDIT_CODE` | 18-character unified social credit code with a valid GB 32100 check character, in either case |
| `BANK_CARD` | 16–19 digits passing Luhn validation; when written in groups of four, it must start with 3–6 |
| `EMAIL` | Common `local@domain.tld` format |

Matches have ASCII alphanumeric boundaries; a JSON escape such as `\n` in serialized text
also counts as a boundary. Digits after `0.` are treated as a fraction and stay. In
tool-call arguments, an identifier sent as a bare JSON number becomes a quoted
placeholder so that the arguments still parse, and it comes back as a string if the model
repeats it. Decimal and negative numbers there stay.

Overlaps are resolved in the order `ID_CARD`, `CREDIT_CODE`, `BANK_CARD`, `PHONE`,
`EMAIL`. Each identifier receives a stable placeholder such as `[PHONE_1]` within the
request. Another spelling of the same identifier (separators, letter case, country prefix)
becomes `[PHONE_1_SAME_VALUE_OTHER_FORMAT_2]`, so that the model can tell both are the same one and each is
restored as written ([ADR-0048](../../docs/adr/0048-redaction-placeholder-spellings.md)).
Literal placeholders already present in the request are never issued. The gateway restores only issued
placeholders, in the same message fields of a successful reply. Non-2xx upstream replies keep their original bodies.
An invalid JSON success body is returned as received with a
`redaction_restore_failed` warning.

With redaction enabled, chat replies include `X-Gateway-Redactions` with the number
of distinct replacements (each spelling counts), including zero. Gateway validation and rate-limit
rejections omit the header. Request logs report per-type counts in `redactions`
after `cache`. The mapping exists only in memory for the current request.

The cache hashes the original request and stores the redacted upstream response.
The chat key segment is `chat-r<fingerprint>` for an enabled type set and `chat`
with redaction disabled. Existing `chat` entries expire according to their TTL.
See [ADR-0027](../../docs/adr/0027-llm-gateway-redaction.md) for the fingerprint and
[ADR-0044](../../docs/adr/0044-redaction-coverage.md) for the coverage and known gaps.

| Environment variable | Default |
|---|---|
| `TRUSTSCF_LLM_GATEWAY_REDACTION_ENABLED` | `true` |
| `TRUSTSCF_LLM_GATEWAY_REDACTION_TYPES` | `PHONE,ID_CARD,CREDIT_CODE,BANK_CARD,EMAIL` |

Use a comma-separated list of enabled types. An environment that already sets the list
must add `CREDIT_CODE` itself. Unknown type names fail startup.
When redaction is disabled, chat uses the original bodies and omits the
redaction header, and the log counts are empty.

## 计费与用量

See the [P4 demo](../../docs/demo/p4.md) for a live run and the resulting usage summary.

Billing records each request admitted to the cache and proxy path in MySQL.
The final served model selects the price and currency. The row snapshots those
prices and uses the UTC date at request completion. Non-2xx requests have zero
tokens and zero cost. Cache hits retain usage and record zero cost, with the
estimated upstream amount in `saved_cost`. Unknown estimates stay null.
The proxy logs `cost`, `currency`, and `priceMissing` after `chargedTokens`.

Rows are written by one background thread. When MySQL fails or the queue is
full, rows go to a spool on local disk and are written later, also after a
restart ([ADR-0040](../../docs/adr/0040-usage-spool.md)). Until then
`/v1/usage` does not include them. The writer logs `usage_record_failed` for
each failed attempt, `usage_store_recovered` when writes work again, and
`usage_dropped` with a `reason` for a row that is lost. The metrics are in the
[metric catalog](../../docs/observability/metrics.md).

| Environment variable | Default | Purpose |
| --- | --- | --- |
| `TRUSTSCF_LLM_GATEWAY_BILLING_ENABLED` | `true` | Enable MySQL, migrations, recording, and the usage endpoint |
| `TRUSTSCF_LLM_GATEWAY_BILLING_QUEUE_CAPACITY` | `10000` | Pending writes in memory |
| `TRUSTSCF_LLM_GATEWAY_BILLING_SPOOL_DIRECTORY` | `<java.io.tmpdir>/trustscf-llm-gateway-usage` | Spool directory; use a persistent path outside temporary environments |
| `TRUSTSCF_LLM_GATEWAY_BILLING_SPOOL_MAX_SIZE` | `32MB` | Spool limit, roughly 70,000 rows |
| `TRUSTSCF_LLM_GATEWAY_BILLING_ADMIN_CALLERS` | empty | Comma-separated caller IDs with cross-caller access |
| `SPRING_DATASOURCE_URL` | supplied by deployment | JDBC URL for `trustscf_llm_gateway` |
| `SPRING_DATASOURCE_USERNAME` / `SPRING_DATASOURCE_PASSWORD` | supplied by deployment | Dedicated `trustscf_llm_gateway` account |

Set `MYSQL_LLM_GATEWAY_PASSWORD` in the MySQL deployment to provision that
account. The gateway reads its login through the datasource variables above.
Flyway initializes the schema when billing is enabled.

Each gateway needs its own spool directory. A second gateway that points to a
directory in use fails to start, so set it when running two on one host. Spool
files hold the same columns as the table and no prompts or answers.

Configure the exact model prices under `trustscf.llm-gateway.billing.prices`:

```yaml
prices:
  - model: qwen/qwen-plus
    currency: CNY
    input-per-million: 0.8
    output-per-million: 2
```

Prices are per million tokens. Models missing from the price list are still
served and recorded. The gateway logs a rate-limited `price_missing` event.

```sh
curl -H 'X-Caller-Id: knowledge' \
  'http://localhost:8080/v1/usage?from=2026-12-01&to=2026-12-11'
```

The date range is inclusive and limited to 31 UTC days. A caller can query its
own usage. An administrator can pass `callerId` or omit it to list all callers.
The endpoint uses the same trusted internal caller ID as proxy requests.
Items group by date, caller, served model, and currency. Totals group by
currency, excluding rows with no currency. Known amounts are eight-decimal
strings. An amount is null when none of the rows in that group has a known
value. Items include `priceMissingRequests` and `usageMissingRequests`.
With billing disabled the endpoint returns 404 `billing_disabled`, and the
gateway does not connect to MySQL.

### Operator reports

`GET /api/llm-gateway/ops/usage` and `GET /api/llm-gateway/ops/cache` (`from`, `to`, same 31-day
limit) serve the admin page (T621, [ADR-0045](../../docs/adr/0045-admin-page.md)). They are the only
paths gateway-edge forwards here, GET only. The caller needs the `OPERATOR` role in `X-Caller-Roles`;
`admin-callers` does not apply. Errors use the platform's problem format, not the OpenAI shape.
The cache report groups by caller, endpoint and requested model. Its hit rate is
`hits / (hits + misses)`, where `misses` includes answers too large to store.

## Observability

Prometheus exposes upstream attempts by provider, endpoint and outcome, plus attempt
latency, route fallback counts and circuit state. An unsuccessful attempt emits an
`upstream_failure` WARN with the request ID and the selected route metadata. Request and
response content and upstream credentials are excluded. A request completion log includes
`usageRecordId` when billing constructed a row, so operators can follow the request ID
from the failure log and then look up the internal billing UUID. See the
[metric catalog](../../docs/observability/metrics.md) and
[drill runbook](../../docs/observability/drill-T502.md).
