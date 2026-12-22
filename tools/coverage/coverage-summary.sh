#!/usr/bin/env bash
# Turns JaCoCo's aggregate CSV into a Markdown table on stdout and a badge (T609, ADR-0032).
# The badge is drawn here, so the README needs no third-party badge or coverage service.
#
# Usage: tools/coverage/coverage-summary.sh <jacoco.csv> <badge.svg>
# Exit 1 when the CSV is missing or has no lines to count, so an empty report never becomes a badge.
set -euo pipefail

if [[ $# -ne 2 ]]; then
  echo "usage: $0 <jacoco.csv> <badge.svg>" >&2
  exit 1
fi
csv="$1"
badge="$2"
if [[ ! -s "$csv" ]]; then
  echo "coverage-summary: $csv is missing; run make coverage first" >&2
  exit 1
fi

# One "module<TAB>lines %<TAB>branches %" row per module, then the total. Columns are found by header name.
# Package and class names contain no commas; the module column is "<report name>/<module name>".
rows="$(awk -F, '
  function pct(covered, missed) { return covered + missed ? sprintf("%.1f", 100 * covered / (covered + missed)) : "-" }
  NR == 1 {
    for (i = 1; i <= NF; i++) col[$i] = i
    if (!("LINE_COVERED" in col) || !("BRANCH_COVERED" in col)) { print "unexpected CSV header" > "/dev/stderr"; exit 1 }
    next
  }
  {
    name = $col["GROUP"]; sub(/^.*[\/:] */, "", name)
    if (!(name in lc)) order[++n] = name
    lc[name] += $col["LINE_COVERED"];   lm[name] += $col["LINE_MISSED"]
    bc[name] += $col["BRANCH_COVERED"]; bm[name] += $col["BRANCH_MISSED"]
    tlc += $col["LINE_COVERED"];   tlm += $col["LINE_MISSED"]
    tbc += $col["BRANCH_COVERED"]; tbm += $col["BRANCH_MISSED"]
  }
  END {
    if (tlc + tlm == 0) exit 1
    for (i = 1; i <= n; i++) print order[i] "\t" pct(lc[order[i]], lm[order[i]]) "\t" pct(bc[order[i]], bm[order[i]])
    print "**Total**\t" pct(tlc, tlm) "\t" pct(tbc, tbm)
  }' "$csv")" || { echo "coverage-summary: no coverage data in $csv" >&2; exit 1; }

echo "Unit test coverage of \`services/\` (integration tests not included)"
echo
echo "| Module | Lines % | Branches % |"
echo "|---|---:|---:|"
awk -F'\t' '{ printf "| %s | %s | %s |\n", $1, $2, $3 }' <<<"$rows"

total="$(tail -n 1 <<<"$rows" | cut -f 2)"
# Round down: 79.9 must not show as 80.
percent="${total%.*}"
if   (( percent >= 80 )); then color="#4c1"
elif (( percent >= 60 )); then color="#97ca00"
elif (( percent >= 40 )); then color="#dfb317"
else color="#e05d44"; fi

mkdir -p "$(dirname "$badge")"
cat > "$badge" <<SVG
<svg xmlns="http://www.w3.org/2000/svg" width="152" height="20" role="img" aria-label="unit test coverage: ${percent}%">
  <title>unit test coverage: ${percent}%</title>
  <clipPath id="r"><rect width="152" height="20" rx="3"/></clipPath>
  <g clip-path="url(#r)">
    <rect width="114" height="20" fill="#555"/>
    <rect x="114" width="38" height="20" fill="${color}"/>
  </g>
  <g fill="#fff" text-anchor="middle" font-family="Verdana,DejaVu Sans,sans-serif" font-size="11">
    <text x="57" y="14" textLength="102">unit test coverage</text>
    <text x="133" y="14">${percent}%</text>
  </g>
</svg>
SVG
