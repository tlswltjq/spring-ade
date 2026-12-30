#!/usr/bin/env bash
# 실제 서버와 대기 시간 없이 중복 제거, 상태 전환, 작업별 오류 처리를 확인합니다.
set -euo pipefail
cd "$(dirname "$0")"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
export tmp
cat >"$tmp/curl" <<'SH'
#!/usr/bin/env bash
set -eu
id=${!#%/handoff}
id=${id##*/}
case "$id" in
  tsk_b*) exit 22 ;;
  tsk_c*) echo '{"id":"other","turn":"ENDED","mover":"NONE"}'; exit 0 ;;
esac
n=$(wc -l <"$tmp/calls")
echo "$id" >>"$tmp/calls"
case $n in
  0|1) turn=QUEUE; mover=ADE ;;
  2) turn=ANSWER; mover=PERSON ;;
  3) turn=ENDED; mover=NONE ;;
  *) exit 2 ;;
esac
printf '{"id":"%s","turn":"%s","mover":"%s"}\n' "$id" "$turn" "$mover"
SH
printf '#!/usr/bin/env bash\n[[ $1 == 60 ]]\n' >"$tmp/sleep"
chmod +x "$tmp/curl" "$tmp/sleep"
export PATH="$tmp:$PATH"
a=tsk_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
b=tsk_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
c=tsk_cccccccccccccccccccccccccccccccc
: >"$tmp/calls"
status=0
./watch-tasks.sh "$a" "$a" "$b" "$c" >"$tmp/out" 2>"$tmp/err" || status=$?
[[ $status == 1 ]]
grep -q "$b" "$tmp/err"
grep -q "$c" "$tmp/err"
jq -se --arg id "$a" 'all(.id == $id) and map(.turn) == ["QUEUE","ANSWER","ENDED"]' "$tmp/out" >/dev/null
[[ $(wc -l <"$tmp/calls") == 4 ]]
: >"$tmp/calls"
./watch-tasks.sh "$a" >"$tmp/single"
cmp "$tmp/out" "$tmp/single"
status=0
./watch-tasks.sh '../bad' 2>/dev/null || status=$?
[[ $status == 2 ]]
