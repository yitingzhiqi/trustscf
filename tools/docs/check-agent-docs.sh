#!/usr/bin/env bash
# Checks that the agent entry files stay usable (task T002):
#   1. CLAUDE.md imports AGENTS.md on its first line, so both tools read one rule set.
#   2. AGENTS.md has the sections every agent relies on.
#   3. Every documented make target (`name: ## help`) in Makefile and *.mk is
#      listed in AGENTS.md section 5 as `make name`.
#   4. The docs skeleton exists (overview, architecture, ADR and task templates).
#
# Usage: tools/docs/check-agent-docs.sh [repo-root]   (default: current directory)
# Exit 0 when everything passes, 1 otherwise. Prints one line per problem.
set -euo pipefail

root="${1:-.}"
fail=0
problem() { echo "check-agent-docs: $*" >&2; fail=1; }

agents="$root/AGENTS.md"
claude="$root/CLAUDE.md"

if [[ ! -f "$agents" ]]; then
  problem "AGENTS.md is missing"
  exit 1
fi

if [[ ! -f "$claude" ]]; then
  problem "CLAUDE.md is missing"
else
  first_line="$(grep -m1 -v '^[[:space:]]*$' "$claude" || true)"
  [[ "$first_line" == "@AGENTS.md" ]] || problem "CLAUDE.md must start with the line '@AGENTS.md' (found: '${first_line}')"
fi

for section in "## 3. 技术栈与版本" "## 4. 目录结构" "## 5. 常用命令" "## 8. 禁止事项" "## 9. 完成定义"; do
  grep -qF -- "$section" "$agents" || problem "AGENTS.md lacks section '$section'"
done

shopt -s globstar nullglob
make_files=()
[[ -f "$root/Makefile" ]] && make_files+=("$root/Makefile")
for f in "$root"/**/*.mk; do
  case "$f" in */target/*|*/node_modules/*) continue ;; esac
  make_files+=("$f")
done

if (( ${#make_files[@]} > 0 )); then
  while IFS= read -r target; do
    grep -qF -- "make $target\`" "$agents" || problem "make target '$target' is not documented in AGENTS.md section 5"
  done < <(grep -hoE '^[a-zA-Z_-]+:.*## ' "${make_files[@]}" | cut -d: -f1 | sort -u)
fi

for doc in docs/00-overview.md docs/01-architecture.md docs/adr/0000-template.md docs/tasks/_template.md docs/workflow.md; do
  [[ -f "$root/$doc" ]] || problem "$doc is missing"
done

if (( fail == 0 )); then
  echo "check-agent-docs: OK"
fi
exit "$fail"
