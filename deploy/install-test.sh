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
    -e 's#^    token:.*#    token: fake\n    api-url: http://127.0.0.1:9\n    git-url: http://127.0.0.1:9#' \
    -e 's#^      credential:.*#      credential: sk-ant-oat-fake#' "$DIR/ade-local.example.yml" \
    | install -m 600 -o ade -g ade /dev/stdin "$DIR/ade-local.yml"

ade start
health "처음 켠 뒤"
ade status

# 밖에서 닿는 port가 없어야 한다. ADE가 여는 것은 서버와 DB뿐이다.
listening=$(ss -Hltn '( sport = :8080 or sport = :3307 )')
[[ $(wc -l <<< "$listening") -eq 2 ]] || fail "듣는 port가 다르다: $listening"
! awk '{ print $4 }' <<< "$listening" | grep -v -E '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):' || fail "밖에서도 접속된다: $listening"

# 화면을 글자 browser로 볼 수 있다. 다른 사용자는 token을 읽지 못한다.
[[ $(runuser -u ade -- w3m -dump http://localhost:8080/ui/tasks) == *작업* ]] || fail "화면이 나오지 않는다"
[[ $(stat -c '%a %U' "$DIR/ade-local.yml") == "600 ade" ]] || fail "설정 파일의 권한이 다르다"

# setup에서 token을 두 번 잘못 넣어도, 켜져 있던 설정은 .bak에 남는다. 가짜 token이라 점검에서 걸린다.
good=$(sha256sum < "$DIR/ade-local.yml")
for _ in 1 2; do
    ! printf '%s\n' y owner/name main './gradlew test' n "sk-ant-oat$(printf 'x%.0s' {1..20})" '' "github_pat_$(printf 'x%.0s' {1..20})" '' n | ade setup \
        || fail "가짜 token으로 setup이 끝났다"
done
[[ $(sha256sum < "$DIR/ade-local.yml.bak") == "$good" ]] || fail "켜져 있던 설정이 사라졌다"
mv "$DIR/ade-local.yml.bak" "$DIR/ade-local.yml"

# Docker가 다시 켜지면 서버도 DB를 기다렸다가 다시 켜진다. 컴퓨터를 다시 켤 때와 같은 순서다.
before=$(systemctl show -p MainPID --value ade)
systemctl restart docker
health "Docker를 다시 켠 뒤"
[[ $(systemctl show -p MainPID --value ade) != "$before" ]] || fail "서버가 다시 켜지지 않았다"

ade stop
[[ $(systemctl show -p Result --value ade) == success ]] || fail "멈춘 것을 실패로 본다"
[[ $(systemctl is-enabled ade) == enabled ]] || fail "컴퓨터를 켤 때 켜지지 않는다"
install -m 600 -o ade -g ade /dev/null "$DIR/ade-local.yml.bak"
ade start
[[ ! -f $DIR/ade-local.yml.bak ]] || fail "켜진 뒤에도 옛 설정이 남았다"
echo "모두 확인했다."
