#!/usr/bin/env bash
# Run from the repository root. Checks inline Markdown links and literal make
# targets in inline and fenced code. Anchor contents are outside this check.
# An IPv4-shaped number immediately after JDK (with zero or one space) is
# treated as a version. This leaves an intentional blind spot at that position.
set -euo pipefail
export LC_ALL=C

if (( $# == 0 )); then
  printf 'Usage: %s FILE...\n' "${0##*/}" >&2
  exit 1
fi

shopt -s globstar nullglob
make_files=()
[[ ! -f Makefile ]] || make_files+=(Makefile)
for file in **/*.mk; do
  [[ -f $file ]] && make_files+=("$file")
done

declare -A targets=()
if (( ${#make_files[@]} > 0 )); then
  rules=$(awk '
    /^[A-Za-z0-9_.-]+([ \t]+[A-Za-z0-9_.-]+)*[ \t]*:/ {
      # An immediate equals after the colons starts a variable assignment.
      if ($0 ~ /^[^:]+:+=/) next
      sub(/:.*/, "")
      for (i = 1; i <= NF; i++) print $i
    }
  ' "${make_files[@]}")
  while IFS= read -r target; do
    [[ -z $target ]] || targets[$target]=1
  done <<< "$rules"
fi

status=0
problem() {
  local detail=${1-}
  if (( sensitive_line )); then detail=''; fi
  printf '%s:%d%s\n' "$file" "$line_number" "${detail:+: $detail}" >&2
  status=1
}

link_pattern='\[[^][]*\]\((<[^>]+>|[^)[:space:]]+)([[:blank:]]+[^)]*)?\)'
check_links() {
  local remaining=$1 link
  while [[ $remaining =~ $link_pattern ]]; do
    link=${BASH_REMATCH[1]}
    remaining=${remaining#*"${BASH_REMATCH[0]}"}
    link=${link#<}
    link=${link%>}
    link=${link%%#*}
    case "$link" in
      ''|http://*|https://*|mailto:*|/*) continue ;;
    esac
    [[ -e $directory/$link ]] || problem 'missing relative link'
  done
}

make_pattern='(^|[^[:alnum:]_./-])make[[:blank:]]+([[:alnum:]_.-]+)'
placeholder_pattern='(^|-)pN(-|$)'
check_make() {
  local code=$1 target demo expanded
  while [[ $code =~ $make_pattern ]]; do
    target=${BASH_REMATCH[2]}
    code=${code#*"${BASH_REMATCH[0]}"}
    # Leave a word boundary for a later make command in the same span.
    code=" $code"
    if [[ $target == demo-* && $target =~ $placeholder_pattern ]]; then
      for demo in p1 p2 p3 p4; do
        expanded=${target/"${BASH_REMATCH[0]}"/"${BASH_REMATCH[1]}$demo${BASH_REMATCH[2]}"}
        [[ ${targets[$expanded]+defined} ]] || problem "undefined make target: $expanded"
      done
    elif [[ ! ${targets[$target]+defined} ]]; then
      problem "undefined make target: $target"
    fi
  done
}

secret_pattern='sk-[A-Za-z0-9]{16,}|-----BEGIN .*PRIVATE KEY-----|AKIA[0-9A-Z]{16}'
octet='(25[0-5]|2[0-4][0-9]|[01]?[0-9]{1,2})'
ipv4_pattern="${octet}[.]${octet}[.]${octet}[.]${octet}"
jdk_prefix='(^|[^[:alnum:]_])JDK ?$'
check_sensitive() {
  local remaining=$1 prefix='' address before
  while [[ $remaining =~ $secret_pattern ]]; do
    remaining=${remaining#*"${BASH_REMATCH[0]}"}
    sensitive_line=1
    problem
  done
  remaining=$1
  while [[ $remaining =~ $ipv4_pattern ]]; do
    address=${BASH_REMATCH[0]}
    before=$prefix${remaining%%"$address"*}
    remaining=${remaining#*"$address"}
    prefix=$before$address
    if [[ $before =~ [0-9.]$ || $remaining =~ ^([0-9]|\.[0-9]) ]]; then
      continue
    fi
    case "$address" in
      127.0.0.1|0.0.0.0) continue ;;
    esac
    if [[ ! $before =~ $jdk_prefix ]]; then
      sensitive_line=1
      problem
    fi
  done
}

fence_pattern='^[[:blank:]]*(`{3,}|~{3,})(.*)$'
# shellcheck disable=SC2016
inline_pattern='(`+)([^`]+)(`+)'
for file in "$@"; do
  line_number=0
  sensitive_line=0
  if [[ ! -f $file || ! -r $file ]]; then
    problem 'unreadable Markdown file'
    continue
  fi
  directory=$(dirname -- "$file")
  fence=''
  while IFS= read -r line || [[ -n $line ]]; do
    line_number=$((line_number + 1))
    sensitive_line=0
    check_sensitive "$line"

    if [[ $line =~ $fence_pattern ]]; then
      delimiter=${BASH_REMATCH[1]}
      suffix=${BASH_REMATCH[2]}
      if [[ -z $fence ]]; then
        fence=$delimiter
        continue
      elif [[ $delimiter == "$fence"* && $suffix =~ ^[[:blank:]]*$ ]]; then
        fence=''
        continue
      fi
    fi
    if [[ -n $fence ]]; then
      check_make "$line"
      continue
    fi

    check_links "$line"
    while [[ $line =~ $inline_pattern ]]; do
      span=${BASH_REMATCH[0]}
      if [[ ${BASH_REMATCH[1]} == "${BASH_REMATCH[3]}" ]]; then
        check_make "${BASH_REMATCH[2]}"
      fi
      line=${line#*"$span"}
    done
  done < "$file"
done

exit "$status"
