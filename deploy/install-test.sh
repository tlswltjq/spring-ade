#!/usr/bin/env bash
# install.sh로 설치한 서버를 확인한다. token은 가짜다. 이 서버의 설정을 덮어쓰므로 CI에서만 돌린다.
set -euo pipefail

DIR=/home/ade/spring-ade

fail() { printf '실패: %s\n' "$*" >&2; exit 1; }
health() {
    for _ in {1..90}; do
        curl -fsS -o /dev/null http://localhost:8080/actuator/health 2> /dev/null && return
        sleep 1
    done
    fail "서버가 답하지 않는다: $1"
}

[[ $* == --overwrite ]] || fail "설정을 덮어써도 되는 서버면 --overwrite를 붙인다"
[[ $(systemctl is-active ade) != active ]] || fail "설정이 없는데 서버가 켜졌다"

# GitHub 대신 아무것도 듣지 않는 port를 준다.
sed -e 's#- name:  .*#- name: owner/name#' \
    -e 's#^    token:.*#    token: github_pat_fake_for_install_test\n    api-url: http://127.0.0.1:9\n    git-url: http://127.0.0.1:9#' \
    -e 's#^      credential:.*#      credential: sk-ant-oat-fake-for-install-test#' "$DIR/ade-local.example.yml" \
    | install -m 600 -o ade -g ade /dev/stdin "$DIR/ade-local.yml"

ade start
health "처음 켠 뒤"
ade status
[[ $(stat -c '%a %U' /run/ade-audit) == "700 ade" ]] || fail "진단용 실행 디렉터리의 권한이 다릅니다."
[[ ! -e /run/ade-audit/database ]] || fail "로컬 모드에서 앱 프로젝트용 DB 정보가 생성됐습니다."
[[ $(stat -c '%a %U' /usr/local/lib/ade-security-audit.py) == "700 root" ]] || fail "진단 명령 권한 오류"
[[ $(ade security audit invalid 2>&1 || true) == *"사용법은 sudo ade security audit"* ]] || fail "진단 명령 설치 오류"

# 대기열 조회는 서버를 거치지 않고 설치한 jar와 설정, DB로 실행한다. 로그인이 없는 서버에서는 화면을 안내하고 실패로 끝난다.
! ade queue > /dev/null 2>&1 || fail "로그인이 없는 서버에서 대기열 명령이 성공했다"
[[ $(ade queue 2>&1 || true) == *"sudo ade ui에서 확인합니다."* ]] || fail "로그인이 없는 서버에서 대기열 명령이 화면을 안내하지 않았다"
# 로그인이 있는 서버의 설정이면 DB를 읽는다. 환경 변수로 준 설정은 파일보다 먼저다. 등록한 프로젝트가 없어 비어 있다.
[[ $(ADE_MODE=app ade queue) == "실행 중 0건, 대기 중 0건"$'\n'"대기 중이거나 실행 중인 일이 없습니다." ]] || fail "대기열 명령이 DB를 읽지 못했다"
# 할 일 조회도 같은 방식이다. 설치한 jar로 설정을 읽고, DB에 연결해 table이 이 버전과 맞는지 보고, 프로젝트를 읽는 데까지 확인한다.
# 등록한 프로젝트가 없어 할 일을 찾는 쿼리는 실행하지 않는다. 그 쿼리는 InboxCommandTest가 확인한다.
! ade inbox > /dev/null 2>&1 || fail "로그인이 없는 서버에서 할 일 명령이 성공했다"
[[ $(ade inbox 2>&1 || true) == *"sudo ade ui에서 확인합니다."* ]] || fail "로그인이 없는 서버에서 할 일 명령이 화면을 안내하지 않았다"
[[ $(ADE_MODE=app ade inbox) == "할 일 0건"$'\n'"답할 질문, 검토할 제안과 PR, 멈춘 작업이 없습니다." ]] || fail "할 일 명령이 DB를 읽지 못했다"

# 밖에서 닿는 port가 없어야 한다. ADE가 여는 것은 서버와 DB뿐이다.
listening=$(ss -Hltn '( sport = :8080 or sport = :3307 )')
[[ $(wc -l <<< "$listening") -eq 2 ]] || fail "듣는 port가 다르다: $listening"
! awk '{ print $4 }' <<< "$listening" | grep -v -E '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):' || fail "밖에서도 접속된다: $listening"

# 화면을 글자 browser로 볼 수 있다. 다른 사용자는 token을 읽지 못한다.
[[ $(runuser -u ade -- env LANG=C.UTF-8 w3m -dump http://localhost:8080/ui/tasks) == *"전체 저장소"* ]] || fail "화면이 나오지 않는다"
[[ $(stat -c '%a %U' "$DIR/ade-local.yml") == "600 ade" ]] || fail "설정 파일의 권한이 다르다"

# setup에서 token을 두 번 잘못 넣어도, 켜져 있던 설정은 .bak에 남는다. 전에 남은 .bak이 있어도 그렇다. 가짜 token이라 점검에서 걸린다.
good=$(sha256sum < "$DIR/ade-local.yml")
install -m 600 -o ade -g ade /dev/null "$DIR/ade-local.yml.bak"
for _ in 1 2; do
    ! printf '%s\n' y owner/name main 'mise use --global node@24' '' '' n "sk-ant-oat$(printf 'x%.0s' {1..20})" '' "github_pat_$(printf 'x%.0s' {1..20})" '' n | ade setup \
        || fail "가짜 token으로 setup이 끝났다"
done
# 고른 언어의 설정을 적고, 점검하면서 설치했다.
grep -A3 "base-branch: 'main'" "$DIR/ade-local.yml" | tr -s ' \n' ' ' | grep -qF "setup: 'mise use --global node@24' allowed-hosts: [registry.npmjs.org] checks:" || fail "setup이 언어를 적지 않았다"
[[ $(docker run --rm "$(docker image ls -q ade-setup)" node --version) == v24.* ]] || fail "점검이 Node를 설치하지 않았다"
[[ $(sha256sum < "$DIR/ade-local.yml.bak") == "$good" ]] || fail "켜져 있던 설정이 사라졌다"
mv "$DIR/ade-local.yml.bak" "$DIR/ade-local.yml"

# Docker가 다시 켜지면 서버도 DB를 기다렸다가 다시 켜진다. 컴퓨터를 다시 켤 때와 같은 순서다.
before=$(systemctl show -p MainPID --value ade)
systemctl restart docker
health "Docker를 다시 켠 뒤"
[[ $(systemctl show -p MainPID --value ade) != "$before" ]] || fail "서버가 다시 켜지지 않았다"

# 백업은 한 시간마다 저절로 하고, 다른 사용자가 읽지 못한다.
db() { docker compose -f "$DIR/docker/compose.yml" exec -T -e MYSQL_PWD=ade db mysql --user=ade ade -Ne "$1" < /dev/null; }
task() { db "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values ('$1', 'owner/name', $2, 'main', '$3', utc_timestamp(6), utc_timestamp(6))"; }
newest() { find /home/ade/backups -name 'ade-*.sql.gz' | sort | tail -n 1; }
[[ $(systemctl is-active ade-backup.timer) == active && $(systemctl is-enabled ade-backup.timer) == enabled ]] || fail "백업이 예약되지 않았다"
# 정각에 걸리면 아래에서 보는 마지막 백업이 달라진다.
systemctl stop ade-backup.timer
task tsk_before 1 FAILED
systemctl start ade-backup
backup=$(newest)
[[ -n $backup && $(stat -c '%a' "$backup") == 600 && $(stat -c '%a' /home/ade/backups) == 700 ]] || fail "백업이 없거나 권한이 다르다: $(stat -c '%a %n' /home/ade/backups "$backup")"
zgrep -q tsk_before "$backup" || fail "백업에 기록이 없다"

# DB의 글에 token이 있으면 백업하지 않는다.
sleep 1
db "update task set failure_reason = 'github_pat_fake_for_install_test'"
! ade backup || fail "token이 든 백업을 만들었다"
[[ $(newest) == "$backup" ]] || fail "token이 든 백업이 남았다"
db "update task set failure_reason = null"

# 되살리면 백업한 때의 기록으로 돌아가고, 되돌리기 전의 기록도 백업으로 남는다. 서버는 기다리던 일을 정리하고 켜진다.
task tsk_after 2 FAILED
echo y | ade restore "$backup"
health "되살린 뒤"
[[ $(db "select group_concat(id) from task") == tsk_before ]] || fail "백업한 때의 기록이 아니다"
[[ $(db "select count(*) from restoration where settled_at is not null") == 1 ]] || fail "되살린 서버가 기다리던 일을 정리하지 않았다"
# 파일을 적지 않으면 마지막 백업이다.
echo y | ade restore
[[ $(db "select group_concat(id order by id) from task") == tsk_after,tsk_before ]] || fail "되돌리기 전의 기록으로 돌아가지 못했다"

# 되살리다 멈췄으면 끝까지 할 때까지 서버를 켜지 않는다.
echo "$backup" > /home/ade/backups/restoring
systemctl stop ade
! ade start || fail "기록이 일부만 있을 수 있는데 서버가 켜졌다"
[[ $(ade queue 2>&1 || true) == "기록을 되살리다 멈췄습니다. sudo ade restore를 끝까지 합니다." ]] || fail "기록이 일부만 있을 수 있는데 대기열을 읽었다"
[[ $(ade inbox 2>&1 || true) == "기록을 되살리다 멈췄습니다. sudo ade restore를 끝까지 합니다." ]] || fail "기록이 일부만 있을 수 있는데 할 일을 읽었다"
systemctl start ade
[[ $(systemctl is-active ade) != active ]] || fail "systemd가 서버를 켰다"
echo y | ade restore
[[ $(db "select group_concat(id) from task") == tsk_before ]] || fail "멈춘 되살리기를 이어서 하지 못했다"
systemctl start ade-backup.timer
ade status

# GitHub 대신 이 서버에 저장소를 두고 release를 만든다. 최신 release의 주소는 GitHub처럼 그 태그의 주소로 넘긴다.
as_ade() { runuser -u ade -- env HOME=/home/ade "$@"; }
current() { as_ade git -C "$DIR" rev-parse HEAD; }
ORIGIN=/home/ade/test-origin
WORK=$ORIGIN/work
github=$(as_ade git -C "$DIR" remote get-url origin)
as_ade mkdir "$ORIGIN"
as_ade git clone -q --bare "$DIR" "$ORIGIN/ade.git"
as_ade git clone -q "$ORIGIN/ade.git" "$WORK"
as_ade tee "$ORIGIN/server.py" > /dev/null <<'EOF'
import http.server, os
class Handler(http.server.SimpleHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/ade/releases/latest":
            self.send_response(302)
            self.send_header("Location", "/ade/releases/tag/" + open("latest").read().strip() if os.path.exists("latest") else "/ade/releases")
            self.end_headers()
        elif self.path.startswith("/ade/releases"):
            self.send_response(200)
            self.end_headers()
        else:
            super().do_GET()
    def log_message(self, *args): pass
http.server.ThreadingHTTPServer(("127.0.0.1", 8099), Handler).serve_forever()
EOF
(cd "$ORIGIN" && exec runuser -u ade -- python3 server.py) &
trap 'pkill -f "^python3 server.py" || true' EXIT
as_ade git -C "$DIR" remote set-url origin http://127.0.0.1:8099/ade.git
# main에 commit을 하나 더한다.
merge() {
    as_ade git -C "$WORK" add -A
    as_ade git -C "$WORK" -c user.name=test -c user.email=test@example.com commit -qm "$1"
    as_ade git -C "$WORK" push -q origin HEAD:main
    as_ade git -C "$ORIGIN/ade.git" update-server-info
}
# 지금의 main으로 release를 만든다.
release() {
    as_ade git -C "$WORK" push -q origin "HEAD:refs/tags/$1"
    as_ade git -C "$ORIGIN/ade.git" update-server-info
    latest "$1"
}
latest() { as_ade tee "$ORIGIN/latest" <<< "$1" > /dev/null; }
for _ in {1..30}; do curl -fsS -o /dev/null http://127.0.0.1:8099/ade/releases 2> /dev/null && break; sleep 1; done

# release가 없으면 바꾸지 않는다. 이미 최신이면 서버를 끊지 않는다.
good=$(current)
as_ade git -C "$ORIGIN/ade.git" update-server-info
! output=$(ade update 2>&1) || fail "release가 없는데 올렸다"
[[ $output == *"아직 release가 없습니다"* && $(current) == "$good" ]] || fail "release가 없을 때의 안내가 다르다: $output"
release v0.0.1
before=$(systemctl show -p MainPID --value ade)
output=$(ade update)
[[ $output == *"이미 최신 버전입니다: v0.0.1"* && $(systemctl show -p MainPID --value ade) == "$before" ]] || fail "이미 최신인데 다시 올렸다: $output"

# 켜지지 않는 버전으로 올렸으면 올리기 전의 버전과 기록으로 돌아간다.
agent=$(docker image inspect -f '{{.Id}}' ade-agent)
! ade rollback || fail "돌아갈 버전이 없는데 돌아갔다"
as_ade tee "$WORK/src/main/resources/db/migration/V9999__broken.sql" <<< 'create table broken (id int); select broken;' > /dev/null
echo 'LABEL broken=1' | as_ade tee -a "$WORK/docker/agent/Dockerfile" > /dev/null
merge "켜지지 않는 버전"
release v0.0.2
! ade update || fail "켜지지 않는 버전으로 올렸는데 성공했다고 한다"
[[ $(db "show tables like 'broken'") == broken && $(docker image inspect -f '{{.Id}}' ade-agent) != "$agent" ]] || fail "새 버전을 켜 보지 않았다"
echo y | ade rollback
health "전의 버전으로 돌아간 뒤"
[[ $(current) == "$good" && $(docker image inspect -f '{{.Id}}' ade-agent) == "$agent" ]] || fail "전의 버전이 아니다"
[[ -z $(db "show tables like 'broken'") && $(db "select group_concat(id) from task") == tsk_before ]] || fail "올리기 전의 기록이 아니다"

# GitHub에 없는 commit이 있으면 버리지 않고 멈춘다.
as_ade git -C "$DIR" -c user.name=test -c user.email=test@example.com commit -q --allow-empty -m "서버에서 만든 commit"
! bash "$DIR/deploy/install.sh" || fail "서버에서 만든 commit을 버렸다"
as_ade git -C "$DIR" reset -q --keep "$good"

# 고른 commit을 받지 못하는 옛 install.sh는 설치하지 않는다.
as_ade git -C "$WORK" checkout -q -b old
as_ade tee "$WORK/deploy/install.sh" <<< 'git pull --ff-only' > /dev/null
as_ade git -C "$WORK" -c user.name=test -c user.email=test@example.com commit -qam "옛 install.sh"
as_ade git -C "$WORK" push -q origin old
as_ade git -C "$WORK" checkout -q -
as_ade git -C "$ORIGIN/ade.git" update-server-info
! ADE_REF=old ade update || fail "옛 install.sh로 설치했다"
[[ $(current) == "$good" ]] || fail "올리지 않았는데 저장소가 바뀌었다"

# release를 모르던 버전의 ade update는 main을 받고 거기의 install.sh를 부른다. main이 앞서 있어도 release로 올린다.
as_ade git -C "$WORK" revert -n HEAD
merge "켜지는 버전"
release v0.0.3
released=$(as_ade git -C "$WORK" rev-parse HEAD)
echo | as_ade tee -a "$WORK/README.md" > /dev/null
merge "아직 release가 아닌 버전"
as_ade git -C "$DIR" pull -q --ff-only
[[ $(current) != "$released" ]] || fail "main이 release보다 앞서지 않는다"
bash "$DIR/deploy/install.sh"
[[ $(current) == "$released" && $(< /home/ade/server.commit) == "$released" ]] || fail "최신 release가 아니다"
status=$(ade status)
[[ $status == *"버전: v0.0.3"* ]] || fail "버전이 다르다: $status"

# Latest를 옛 release로 바꿔도 내려가지 않는다. DB의 모양이 그대로면 rollback은 올린 뒤의 기록을 잃지 않는다.
latest v0.0.1
! ade update || fail "옛 버전으로 내려갔다"
[[ $(current) == "$released" ]] || fail "올리지 않았는데 저장소가 바뀌었다"
task tsk_updated 3 FAILED
echo y | ade rollback
[[ $(current) == "$good" ]] || fail "전의 버전이 아니다"
[[ $(db "select group_concat(id order by id) from task") == tsk_before,tsk_updated ]] || fail "올린 뒤의 기록을 잃었다"
as_ade git -C "$DIR" remote set-url origin "$github"

ade stop
[[ $(systemctl show -p Result --value ade) == success ]] || fail "멈춘 것을 실패로 본다"
[[ $(systemctl is-enabled ade) == enabled ]] || fail "컴퓨터를 켤 때 켜지지 않는다"
ade start
echo "모두 확인했다."
