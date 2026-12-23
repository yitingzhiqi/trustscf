# mcp-server

Read-only [MCP](https://modelcontextprotocol.io) server (T626, ADR-0050). Clients reach it through gateway-edge at
`/api/mcp` (Streamable HTTP, stateless). Tools and client setup: [docs/mcp.md](../../docs/mcp.md).

It has no database, no model key and no identity of its own. gateway-edge verifies the JWT and writes
`X-Caller-Id` and `X-Caller-Roles`; mcp-server passes both on to every service it reads, and that service decides
what the caller may see. **Never expose it directly**: like the other services it trusts those headers.

## Configuration

| Variable | Required |
| --- | --- |
| `TRUSTSCF_MCP_SCF_CORE_BASE_URL` | yes |
| `TRUSTSCF_MCP_IOT_INGEST_BASE_URL` | yes |
| `TRUSTSCF_MCP_RECONCILE_BASE_URL` | yes |
| `TRUSTSCF_MCP_LEDGER_BASE_URL` | yes |
| `TRUSTSCF_MCP_KNOWLEDGE_BASE_URL` | yes |

A missing address stops the service at startup.

## Adding a tool

1. Add an `@McpTool` method to one of the `*Tools` classes. Set `readOnlyHint = true` (anything else does not start)
   and `generateOutputSchema = true`.
2. Take `McpTransportContext` as the first parameter and pass `Caller.from(context)` to `Downstream`.
3. Check every argument with `Arguments` before it becomes part of a URL.
4. Add the tool to `McpServerTest` and to the table in `docs/mcp.md`.
5. Add a question that needs it to `src/test/resources/tool-choice/tasks.json`; `ToolChoiceTest` fails until every
   tool has one.

## Can a model pick the right tool?

`make mcp-eval` measures it with real models and costs tokens (T627, results in
[docs/eval](../../docs/eval/mcp-tool-choice-2026-12-23.md)). It starts the real server over synthetic data, gives the
model the tool list exactly as an MCP client sees it, and scores the calls and the answer by rules.

```sh
make mcp-eval TASKS=S01,CHAIN                  # some questions or categories, Qwen, once
make mcp-eval MODELS=qwen,deepseek REPEAT=5    # everything: about 2.9 million input tokens
```

`target/mcp-eval` gets `report.md` and `results.json` with every call and answer. Read the answers before quoting a
number: the patterns misjudged some in both directions in the first round. Run it again after changing a tool's name,
description or parameters.
