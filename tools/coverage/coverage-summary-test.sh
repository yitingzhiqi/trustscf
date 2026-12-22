#!/usr/bin/env bash
# Self-test for coverage-summary.sh, plus a check that the aggregate report lists every services/ module.
# Usage: tools/coverage/coverage-summary-test.sh   (from anywhere)
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$here/../.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
failures=0
check() { # check <name> <condition exit code>
  if [[ "$2" == 0 ]]; then echo "ok   $1"; else echo "FAIL $1"; failures=$((failures + 1)); fi
}
has() { local code=0; grep -qF -- "$2" "$1" || code=1; echo "$code"; }

header="GROUP,PACKAGE,CLASS,INSTRUCTION_MISSED,INSTRUCTION_COVERED,BRANCH_MISSED,BRANCH_COVERED,LINE_MISSED,LINE_COVERED,COMPLEXITY_MISSED,COMPLEXITY_COVERED,METHOD_MISSED,METHOD_COVERED"

# Two classes of one module and one of another: weighted totals, not an average of percentages.
printf '%s\n' "$header" \
  "Report/Alpha,p,A,0,0,1,3,10,90,0,0,0,0" \
  "Report/Alpha,p,B,0,0,0,0,10,90,0,0,0,0" \
  "Report/Beta,p,C,0,0,0,0,100,0,0,0,0,0" > "$work/ok.csv"
"$here/coverage-summary.sh" "$work/ok.csv" "$work/out/badge.svg" > "$work/ok.md"
check "module row sums its classes" "$(has "$work/ok.md" "| Alpha | 90.0 | 75.0 |")"
check "module without branches shows a dash" "$(has "$work/ok.md" "| Beta | 0.0 | - |")"
check "total is weighted by lines" "$(has "$work/ok.md" "| **Total** | 60.0 | 75.0 |")"
check "badge shows the total" "$(has "$work/out/badge.svg" ">60%<")"

# 799 of 1000 lines: 79.9 rounds down to 79 and keeps the lower colour.
printf '%s\n' "$header" "Report/Alpha,p,A,0,0,0,0,201,799,0,0,0,0" > "$work/edge.csv"
"$here/coverage-summary.sh" "$work/edge.csv" "$work/edge.svg" > /dev/null
check "badge rounds down" "$(has "$work/edge.svg" ">79%<")"
check "79% is not in the top colour" "$(has "$work/edge.svg" "#97ca00")"

printf '%s\n' "$header" > "$work/empty.csv"
code=0; "$here/coverage-summary.sh" "$work/empty.csv" "$work/empty.svg" > /dev/null 2>&1 || code=$?
check "report without classes fails" "$([[ $code == 1 && ! -e "$work/empty.svg" ]] && echo 0 || echo 1)"
code=0; "$here/coverage-summary.sh" "$work/none.csv" "$work/none.svg" > /dev/null 2>&1 || code=$?
check "missing report fails" "$([[ $code == 1 ]] && echo 0 || echo 1)"

# Every module of services/pom.xml must be a dependency of the aggregate module.
missing="$(comm -23 \
  <(sed -n 's:.*<module>\(.*\)</module>.*:\1:p' "$root/services/pom.xml" | sort) \
  <(sed -n 's:.*<artifactId>\(.*\)</artifactId>.*:\1:p' "$here/pom.xml" | sort))"
[[ -z "$missing" ]] || echo "not in tools/coverage/pom.xml: $missing"
check "all services modules are aggregated" "$([[ -z "$missing" ]] && echo 0 || echo 1)"

(( failures == 0 )) || exit 1
