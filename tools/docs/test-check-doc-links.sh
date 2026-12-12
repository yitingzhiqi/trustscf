#!/usr/bin/env bash
# The backticks in Markdown fixtures are literal.
# shellcheck disable=SC2016
set -euo pipefail

checker=$(cd -- "$(dirname -- "$0")" && pwd)/check-doc-links.sh
fixture=$(mktemp -d)
trap 'rm -rf -- "$fixture"' EXIT
cd "$fixture"

mkdir -p docs/assets 'docs/with spaces' mk
touch docs/assets/ok.md
cat > Makefile <<'MAKE'
verify: ## Test target
demo-p1-down demo-p2-down:
demo-p3-down: verify
demo-p1-check demo-p2-check demo-p3-check:
MAKE
cat > mk/demo.mk <<'MAKE'
demo-p4-down:
demo-env:
not-a-target := value
another-variable ::= value
MAKE

passed=0
total=0
check() {
  local name=$1 expected_status=$2 expected_output=$3
  local output exit_code=0
  shift 3
  total=$((total + 1))
  printf '%s\n' "$@" > docs/case.md
  output=$("$checker" docs/case.md 2>&1) || exit_code=$?
  if [[ $exit_code == "$expected_status" && $output == "$expected_output" ]]; then
    passed=$((passed + 1))
    printf 'PASS %s\n' "$name"
  else
    # The raw failure output could contain a matched fixture value.
    printf 'FAIL %s (exit %s, expected %s; check exact diagnostic)\n' \
      "$name" "$exit_code" "$expected_status" >&2
  fi
}

check 'relative file and directory' 0 '' '[file](assets/ok.md) [directory](assets/)'
check 'relative parent' 0 '' '[parent](../Makefile)'
check 'space in link path' 0 '' '[directory](<with spaces>)'
check 'missing relative link' 1 'docs/case.md:1: missing relative link' '[missing](assets/no.md)'
check 'file anchor and same-page anchor' 0 '' '[file](assets/ok.md#unknown) [here](#chapter)'
check 'anchor on missing file' 1 'docs/case.md:1: missing relative link' '[missing](no.md#chapter)'
check 'external links' 0 '' '[web](https://example.org/x) [web](http://example.org) [mail](mailto:example@example.org)'
check 'target in Makefile' 0 '' 'Run `make verify`.'
check 'missing target' 1 'docs/case.md:1: undefined make target: missing' 'Run `make missing`.'
check 'make variable is not a target' 1 $'docs/case.md:1: undefined make target: not-a-target\ndocs/case.md:1: undefined make target: another-variable' '`make not-a-target` or `make another-variable`'
check 'variables before make and target in included file' 0 '' '`KEEP=1 make demo-p3-down` and `CHAIN=fisco make demo-env`'
check 'fenced code' 1 'docs/case.md:2: undefined make target: missing' '```bash' 'KEEP=1 make missing' '```'
check 'tilde fence, then prose' 0 '' '~~~bash' 'make verify' '~~~' 'make missing'
check 'prose outside code' 0 '' 'Run make missing in this example.'
check 'multiple make commands in code' 1 'docs/case.md:1: undefined make target: missing' '`make verify && make missing`'
check 'placeholder expands all targets' 0 '' '`make demo-pN-down`'
check 'placeholder expands missing target' 1 'docs/case.md:1: undefined make target: demo-p4-check' '`make demo-pN-check`'
check 'placeholder requires an entire target segment' 1 'docs/case.md:1: undefined make target: demo-pNx' '`make demo-pNx`'

printf -v random_pattern '%016d' 0
printf -v test_address '%s.%s.%s.%s' 192 0 2 1
printf -v version '%s.%s.%s.%s' 25 0 5 1
check 'model key pattern' 1 'docs/case.md:2' '# fixture' "sk-$random_pattern"
check 'sensitive text never appears in another diagnostic' 1 $'docs/case.md:1\ndocs/case.md:1' "\`make sk-$random_pattern\`"
check 'private key header' 1 'docs/case.md:1' "-----BEGIN RSA PRIVATE KEY-----"
check 'AWS key pattern' 1 'docs/case.md:1' "AKIA$random_pattern"
check 'IPv4 pattern inside code' 1 'docs/case.md:2' '```text' "$test_address:443" '```'
check 'IPv4 and localhost exceptions' 0 '' 'localhost 127.0.0.1 0.0.0.0'
check 'JDK version exception' 0 '' "JDK $version; JDK$version"
check 'IPv4 after JDK version still detected' 1 'docs/case.md:1' "JDK $version connects to $test_address."
check 'four segments without JDK prefix' 1 'docs/case.md:1' "Version $version"
check 'extra whitespace is outside the JDK exception' 1 'docs/case.md:1' "JDK  $version"

printf '%d/%d cases passed\n' "$passed" "$total"
(( passed == total ))
