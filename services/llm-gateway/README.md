# LLM gateway

An internal Spring MVC service that forwards OpenAI-compatible requests. Send a JSON object
with `model` set to `<provider>/<model-name>`, such as `qwen/qwen-plus`, and an
`X-Caller-Id` matching `[A-Za-z0-9:._-]{1,64}`.

| POST endpoint | Providers | Upstream path |
|---|---|---|
| `/v1/chat/completions` | Qwen, DeepSeek, OpenAI | `/chat/completions` |
| `/v1/embeddings` | Qwen | `/embeddings` |
| `/v1/reranks` | Qwen | `/reranks` (on the Qwen rerank base URL) |

The gateway strips the provider prefix and forwards all other JSON fields, including tools
and vendor extensions. It uses its own vendor key and drops the client's authorization
and caller ID before forwarding. For responses within the body limit, the gateway returns
the upstream status, body and Content-Type as received, with Retry-After included for 429.
Tool execution stays in the calling service.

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
| `connect-timeout` | `TRUSTSCF_LLM_GATEWAY_CONNECT_TIMEOUT` | 5 s |
| `read-timeout` | `TRUSTSCF_LLM_GATEWAY_READ_TIMEOUT` | 120 s |
| `max-request-body` | `TRUSTSCF_LLM_GATEWAY_MAX_REQUEST_BODY` | 2 MiB |
| `max-response-body` | `TRUSTSCF_LLM_GATEWAY_MAX_RESPONSE_BODY` | 16 MiB |

On a service already using `ModelClient`, set `TRUSTSCF_AI_GATEWAY_ENABLED=true` and
`TRUSTSCF_AI_GATEWAY_URL=http://llm-gateway:8080` (the root URL). Set
`TRUSTSCF_AI_GATEWAY_CALLER_ID` to override the service's `spring.application.name`.
The equivalent properties under `trustscf.ai.gateway` are `enabled`, `base-url`, and
`caller-id`. Vendor keys are needed only on the gateway for these calls.

## Gateway errors

The gateway's own errors use `{"error":{"message":"...","type":"...","code":"..."}}`.

| HTTP status | Code | Condition |
|---|---|---|
| 401 | `invalid_caller_id` | Missing or invalid `X-Caller-Id` |
| 400 | `invalid_json`, `invalid_model` | Body is not a JSON object or model is missing or malformed |
| 400 | `unknown_provider`, `provider_unsupported` | Unknown provider, unsupported endpoint for that provider, or Claude |
| 400 | `stream_unsupported` | `stream: true` |
| 413 | `body_too_large` | Request body exceeds the limit |
| 503 | `provider_unavailable` | Provider key is missing |
| 502 | `upstream_io` | Upstream connection or read failed |
| 502 | `upstream_body_too_large` | Upstream body exceeds the limit |
| 504 | `upstream_timeout` | Upstream connection or read timed out |
