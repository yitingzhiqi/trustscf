#!/usr/bin/env bash
# Self-test for check-agent-docs.sh: builds throw-away fixture repos and checks
# the pass case plus each failure the checker is meant to catch.
# Usage: tools/docs/check-agent-docs-test.sh
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
checker="$here/check-agent-docs.sh"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0

make_fixture() {
  local dir="$1"
  mkdir -p "$dir/docs/adr" "$dir/docs/tasks" "$dir/deploy"
  printf '@AGENTS.md\n\n# extra\n' > "$dir/CLAUDE.md"
  cat > "$dir/AGENTS.md" <<'MD'
# AGENTS.md
## 3. 技术栈与版本
## 4. 目录结构
## 5. 常用命令
| `make verify` | build |
| `make up-base` / `make down` | deps |
## 8. 禁止事项
## 9. 完成定义
MD
  printf 'verify: ## Build\n\t@true\ninternal:\n\t@true\n' > "$dir/Makefile"
  printf 'up-base: ## Start\n\t@true\ndown: ## Stop\n\t@true\n' > "$dir/deploy/deps.mk"
  for f in docs/00-overview.md docs/01-architecture.md docs/adr/0000-template.md docs/tasks/_template.md docs/workflow.md; do
    echo x > "$dir/$f"
  done
}

# expect <name> <expected exit code> <expected message fragment or ''> <fixture dir>
expect() {
  local name="$1" want="$2" fragment="$3" dir="$4" out code=0
  out="$("$checker" "$dir" 2>&1)" || code=$?
  if [[ "$code" != "$want" ]] || [[ -n "$fragment" && "$out" != *"$fragment"* ]]; then
    echo "FAIL $name: exit $code, output: $out"
    failures=$((failures + 1))
  else
    echo "ok   $name"
  fi
}

d="$work/pass"; make_fixture "$d"
expect "valid fixture passes" 0 "OK" "$d"

d="$work/no-import"; make_fixture "$d"; printf '# rules copied by hand\n' > "$d/CLAUDE.md"
expect "CLAUDE.md without import fails" 1 "must start with the line '@AGENTS.md'" "$d"

d="$work/blank-first"; make_fixture "$d"; printf '\n\n@AGENTS.md\n' > "$d/CLAUDE.md"
expect "leading blank lines are tolerated" 0 "OK" "$d"

d="$work/undocumented"; make_fixture "$d"; printf 'perf: ## Run k6\n\t@true\n' >> "$d/Makefile"
expect "undocumented Makefile target fails" 1 "'perf' is not documented" "$d"

d="$work/undocumented-mk"; make_fixture "$d"; printf 'backup: ## Back up\n\t@true\n' >> "$d/deploy/deps.mk"
expect "undocumented target in included .mk fails" 1 "'backup' is not documented" "$d"

d="$work/prefix"; make_fixture "$d"; printf 'up: ## Start all\n\t@true\n' >> "$d/Makefile"
expect "target that is only a prefix of a documented one fails" 1 "'up' is not documented" "$d"

d="$work/section"; make_fixture "$d"; sed -i '/禁止事项/d' "$d/AGENTS.md"
expect "missing section fails" 1 "lacks section '## 8. 禁止事项'" "$d"

d="$work/template"; make_fixture "$d"; rm "$d/docs/tasks/_template.md"
expect "missing task template fails" 1 "docs/tasks/_template.md is missing" "$d"

d="$work/no-agents"; make_fixture "$d"; rm "$d/AGENTS.md"
expect "missing AGENTS.md fails" 1 "AGENTS.md is missing" "$d"

if (( failures > 0 )); then
  echo "$failures check(s) failed"
  exit 1
fi
echo "all checks passed"
