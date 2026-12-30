#!/usr/bin/env bash
# 로컬 ADE에서 작업별로 달라진 인계 정보만 한 줄씩 출력합니다.
set -euo pipefail
if (( $# == 0 )); then
  echo "사용법: $0 작업ID [작업ID ...]" >&2
  exit 2
fi
for program in curl jq; do
  command -v "$program" >/dev/null || { echo "$program 설치가 필요합니다." >&2; exit 2; }
done
declare -A previous=()
for id in "$@"; do
  [[ $id =~ ^tsk_[0-9a-f]{32}$ ]] || { echo "작업 ID 형식을 확인하세요." >&2; exit 2; }
  previous[$id]=''
done

failed=0
while (( ${#previous[@]} )); do
  for id in "${!previous[@]}"; do
    if ! current=$(curl -q -fsS --noproxy '*' --max-time 15 "http://127.0.0.1:8080/tasks/$id/handoff" |
        jq -sceS --arg id "$id" 'select(length == 1) | .[0] | select(.id == $id and .turn and .mover)'); then
      echo "$id 조회를 중단했습니다. 연결과 작업 ID를 확인하세요." >&2
      unset 'previous[$id]'
      failed=1
      continue
    fi
    if [[ $current != "${previous[$id]}" ]]; then
      printf '%s\n' "$current"
      previous[$id]=$current
    fi
    if jq -e '.mover == "NONE"' >/dev/null <<<"$current"; then
      unset 'previous[$id]'
    fi
  done
  if (( ${#previous[@]} )); then sleep 60; fi
done
exit "$failed"
