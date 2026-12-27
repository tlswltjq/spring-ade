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
systemctl start ade
[[ $(systemctl is-active ade) != active ]] || fail "systemd가 서버를 켰다"
echo y | ade restore
[[ $(db "select group_concat(id) from task") == tsk_before ]] || fail "멈춘 되살리기를 이어서 하지 못했다"
systemctl start ade-backup.timer
ade status

# 켜지지 않는 버전으로 올렸으면 올리기 전의 버전과 기록으로 돌아간다. 원격 저장소 대신 여기에 commit을 만들어 올린다.
commit() { as_ade git -C "$DIR" add -A && as_ade git -C "$DIR" -c user.name=test -c user.email=test@example.com commit -qm "$1"; }
as_ade() { runuser -u ade -- env HOME=/home/ade "$@"; }
good=$(as_ade git -C "$DIR" rev-parse HEAD)
agent=$(docker image inspect -f '{{.Id}}' ade-agent)
! ade rollback || fail "돌아갈 버전이 없는데 돌아갔다"
as_ade tee "$DIR/src/main/resources/db/migration/V9999__broken.sql" <<< 'create table broken (id int); select broken;' > /dev/null
echo 'LABEL broken=1' | as_ade tee -a "$DIR/docker/agent/Dockerfile" > /dev/null
commit "켜지지 않는 버전"
! bash "$DIR/deploy/install.sh" || fail "켜지지 않는 버전으로 올렸는데 성공했다고 한다"
[[ $(db "show tables like 'broken'") == broken && $(docker image inspect -f '{{.Id}}' ade-agent) != "$agent" ]] || fail "새 버전을 켜 보지 않았다"
echo y | ade rollback
health "전의 버전으로 돌아간 뒤"
[[ $(as_ade git -C "$DIR" rev-parse HEAD) == "$good" && $(docker image inspect -f '{{.Id}}' ade-agent) == "$agent" ]] || fail "전의 버전이 아니다"
[[ -z $(db "show tables like 'broken'") && $(db "select group_concat(id) from task") == tsk_before ]] || fail "올리기 전의 기록이 아니다"

# DB의 모양이 그대로면 올린 뒤의 기록을 잃지 않는다.
echo | as_ade tee -a "$DIR/README.md" > /dev/null
commit "켜지는 버전"
bash "$DIR/deploy/install.sh"
task tsk_updated 3 FAILED
echo y | ade rollback
[[ $(as_ade git -C "$DIR" rev-parse HEAD) == "$good" ]] || fail "전의 버전이 아니다"
[[ $(db "select group_concat(id order by id) from task") == tsk_before,tsk_updated ]] || fail "올린 뒤의 기록을 잃었다"

ade stop
[[ $(systemctl show -p Result --value ade) == success ]] || fail "멈춘 것을 실패로 본다"
[[ $(systemctl is-enabled ade) == enabled ]] || fail "컴퓨터를 켤 때 켜지지 않는다"
ade start
echo "모두 확인했다."
