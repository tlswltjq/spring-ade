#!/usr/bin/env bash
# 켜 둔 체험(demo/compose.yml)에서 안내한 것이 모두 되는지 본다. 사람 대신 댓글을 쓰고, 서버를 강제로 끄고, 병합한다. 3분쯤 걸린다. jq가 필요하다.
# 이슈의 /ade는 한 번만 확인할 수 있다. 다시 돌리려면 체험을 지우고 새로 켠다.
set -euo pipefail

github="http://localhost:${ADE_DEMO_GITHUB_PORT:-8091}/octo/sample"
ade="http://localhost:${ADE_DEMO_PORT:-8090}"
compose=(docker compose -f "$(dirname "$0")/compose.yml")

say() { echo "[$(date +%T)] $*"; }

# 서버가 꺼져 있는 동안에도 부른다. 그때는 빈 값이다.
fetch() { curl --fail --silent --max-time 5 "$@" || true; }

comment() { curl --fail --silent --show-error --data-urlencode "body=$2" "$github/$1/comment"; }

# 쓰는 법: until_ok <설명> <명령...>
until_ok() {
    local what="$1"
    shift
    for _ in {1..120}; do
        if "$@"; then
            say "확인: $what"
            return
        fi
        sleep 1
    done
    say "2분 안에 되지 않았다: $what"
    "${compose[@]}" logs --tail 60 ade
    exit 1
}

task_of() { fetch "$ade/ui/tasks" | tr -d '\n' | grep -oE 'id="tsk_[0-9a-f]+"[^#]*#[0-9]+<' | sed -nE "s/^id=\"([^\"]+)\".*#$1<\$/\\1/p" | head -1; }

# 쓰는 법: task <이슈> <jq 조건>
task() {
    local id
    id="$(task_of "$1")"
    [ -n "$id" ] && fetch "$ade/tasks/$id" | jq --exit-status "$2" > /dev/null 2>&1
}

page() { fetch "$github/$1" | grep --quiet -- "$2"; }

until_ok "ADE의 화면에 체험용이라고 나온다" bash -c "curl --silent $ade/ui/tasks | grep --quiet '모두 가짜입니다'"
until_ok "가짜 GitHub의 화면에 가짜라고 나온다" page "" "가짜 GitHub입니다"

say "이슈 101을 맡긴다"
comment issues/101 "/ade"
until_ok "agent가 실행 중이다" task 101 '.attempts[-1].status == "RUNNING"'
sleep 3
say "서버를 강제로 끝낸다"
"${compose[@]}" kill ade
"${compose[@]}" start ade
until_ok "끊긴 시도를 남기고 새 시도로 이어 간다" task 101 '[.attempts[].status] == ["INTERRUPTED", "RUNNING"]'
until_ok "PR을 열었다" task 101 '.pullRequest != null'
until_ok "실패한 CI를 고쳤다" task 101 '.fixes[0].result == "PUSHED" and .pullRequest.ciStatus == "PASSED"'
say "PR에 댓글로 시킨다"
comment pull/1 "/ade 바꾼 이유를 문서에도 적어 줘"
until_ok "댓글로 시킨 것을 했다" task 101 '.fixes[1].result == "PUSHED"'
until_ok "PR에 답을 달았다" page pull/1 "docs/101.md를 더했다"
until_ok "더한 commit의 CI도 통과했다" page pull/1 "CI 통과"
curl --fail --silent --show-error -X POST "$github/pull/1/merge"
until_ok "병합한 것을 알아챘다" task 101 '.pullRequest.state == "MERGED"'

say "이슈 102와 103을 맡긴다"
comment issues/102 "/ade"
comment issues/103 "/ade"
until_ok "사용 한도에 걸려 기다린다" task 102 '.status == "QUEUED" and .attempts[0].status == "LIMIT_EXCEEDED"'
until_ok "한도가 풀린 뒤 PR을 열었다" task 102 '.pullRequest != null and (.attempts | length) == 2'
until_ok "틀리게 고친 것은 검증이 막았다" task 103 '.attempts[0].failureReason // "" | contains("9000 이어야 한다")'
until_ok "실패한 내용을 받아 고친 뒤 PR을 열었다" task 103 '.pullRequest != null and (.attempts | length) == 2'
say "모두 되었다"
