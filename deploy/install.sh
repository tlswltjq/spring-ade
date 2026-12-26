#!/usr/bin/env bash
# Ubuntu 24.04나 20.04 서버(x86이나 ARM)를 ADE를 켤 수 있는 상태로 만든다. 다시 실행하면 새 버전으로 올린다.
#   curl -fsSL https://raw.githubusercontent.com/tlswltjq/spring-ade/main/deploy/install.sh | sudo bash
# token은 다루지 않는다. 설치한 뒤에 sudo ade setup이 묻는다.
set -euo pipefail

REPO=${ADE_REPO:-https://github.com/tlswltjq/spring-ade.git}
REF=${ADE_REF:-main}
HOME_DIR=/home/ade
DIR=$HOME_DIR/spring-ade
PREVIOUS=$HOME_DIR/previous

step() { printf '\n== %s\n' "$*"; }
fail() { printf '%s\n' "$*" >&2; exit 1; }
as_ade() { runuser -u ade -- env HOME="$HOME_DIR" LANG=C.UTF-8 "$@"; }
# 서버를 처음 켠 직후에는 Ubuntu의 자동 업데이트가 apt를 잡고 있을 때가 있다.
apt() { DEBIAN_FRONTEND=noninteractive NEEDRESTART_MODE=a apt-get -y -o DPkg::Lock::Timeout=900 "$@"; }

# apt update는 다른 apt가 목록을 받고 있으면 기다리지 않고 실패한다.
apt_update() {
    for _ in {1..60}; do
        apt update && break
        sleep 10
    done
}
old_git() { dpkg --compare-versions "$(git version | awk '{ print $3 }')" lt 2.31; }

# 내려받다 끊긴 script가 반만 실행되지 않게 전부 읽은 뒤 맨 아래에서 부른다.
main() {
    [[ $EUID -eq 0 ]] || fail "root로 실행합니다: sudo bash"
    # 남겨 둔 버전과 되살리던 백업을 새것으로 바꾸게 된다.
    [[ ! -f $PREVIOUS/rolling ]] || fail "올리기 전의 버전으로 돌아가다 멈췄습니다. sudo ade rollback을 다시 합니다."
    [[ ! -f $HOME_DIR/backups/restoring ]] || fail "기록을 되살리다 멈췄습니다. sudo ade restore를 끝까지 합니다."
    . /etc/os-release
    [[ $ID == ubuntu && $VERSION_ID =~ ^(24|20)\.04$ ]] || fail "Ubuntu 24.04와 20.04에서만 확인했습니다. 이 서버는 $PRETTY_NAME 입니다."
    cd /

    step "필요한 프로그램"
    local packages=(ca-certificates curl git jq nano openjdk-21-jdk-headless w3m)
    # 이미 있는 Docker는 건드리지 않는다. Docker의 package와 Ubuntu의 package는 함께 설치되지 않는다.
    command -v docker > /dev/null || packages+=(docker.io docker-buildx docker-compose-v2)
    # 20.04의 Docker package는 26이다. 설치한 뒤에 멈추면 그 Docker가 남아 다시 실행해도 멈춘다.
    [[ $VERSION_ID != 20.04 ]] || command -v docker > /dev/null \
        || fail "Ubuntu 20.04에서는 Docker 28 이상을 먼저 설치합니다: https://docs.docker.com/engine/install/ubuntu/"
    apt_update
    apt install --no-install-recommends "${packages[@]}"
    # 서버는 git 2.31부터 되는 방법으로 token을 넘긴다. Ubuntu 20.04의 git은 2.25라 git이 배포하는 새 버전을 쓴다.
    if old_git; then
        apt install --no-install-recommends software-properties-common
        add-apt-repository -y -n ppa:git-core/ppa
        apt_update
        apt install --no-install-recommends git
        ! old_git || fail "git 2.31 이상을 설치하지 못했습니다. 다시 실행합니다."
    fi
    systemctl enable --now docker
    local version
    version=$(docker version --format '{{.Server.Version}}')
    # 28보다 낮으면 agent의 network를 격리하지 못한다(docker/compose.yml).
    (( ${version%%.*} >= 28 )) || fail "Docker 28 이상이 필요합니다. 지금은 $version 입니다."

    step "사용자 ade와 저장소"
    id ade > /dev/null 2>&1 || useradd --create-home --shell /bin/bash ade
    chmod 750 "$HOME_DIR"
    # Docker를 쓸 수 있으면 root와 다름없다. ade로 도는 것은 ADE의 서버뿐이다. agent는 container 안에서 돈다.
    usermod -aG docker ade
    if [[ -d $DIR ]]; then
        as_ade git -C "$DIR" pull --ff-only
    else
        as_ade git clone --branch "$REF" "$REPO" "$DIR"
    fi
    cd "$DIR"
    keep_previous

    step "agent의 image, DB, proxy"
    as_ade docker compose -f docker/compose.yml build agent proxy
    as_ade docker compose -f docker/compose.yml up -d --wait
    # 허용한 주소의 목록은 proxy를 다시 켜야 읽는다.
    as_ade docker compose -f docker/compose.yml restart proxy
    as_ade docker compose -f docker/compose.yml up -d --wait
    # 새로 만들어 이름이 떨어진 옛 image를 지운다. 하나가 1GB를 넘는다.
    docker image prune -f --filter label=com.docker.compose.project=ade

    step "서버"
    # 옛 버전의 jar가 남아 있으면 어느 것인지 알 수 없다.
    as_ade rm -rf build/libs
    as_ade ./gradlew --no-daemon --console=plain bootJar
    as_ade cp build/libs/spring-ade-*.jar "$HOME_DIR/server.jar.new"
    bash deploy/ade swap
    [[ -f ade-local.yml ]] || step "설치했습니다. sudo ade setup으로 저장소와 token을 넣습니다."
}

# 새 버전에 문제가 있으면 돌아올 수 있게(ade rollback) 지금 것을 남긴다. image를 새로 만들기 전에 한다.
keep_previous() {
    local commit
    # 늦게 켜져 ade가 보지 못했어도 지금 돌고 있으면 켜지는 버전이다.
    if [[ -f $HOME_DIR/server.commit ]] && curl -fsS -m 5 -o /dev/null http://localhost:8080/actuator/health 2> /dev/null; then
        cp "$HOME_DIR/server.commit" "$HOME_DIR/server.good"
    fi
    # 켜진 적이 있는 버전만 남긴다. 켜지지 않는 버전에서 다시 올리는 것이면 전에 남긴 것을 둔다.
    [[ -f $HOME_DIR/server.commit ]] && cmp -s "$HOME_DIR/server.commit" "$HOME_DIR/server.good" || return 0
    commit=$(< "$HOME_DIR/server.commit")
    # 새 버전이 아니거나, 앞의 것이 올리다가 멈춰 이미 남겼다. 그사이 image는 새것으로 바뀌었을 수 있다.
    [[ $commit != "$(as_ade git rev-parse HEAD)" && $commit != "$(cat "$PREVIOUS/commit" 2> /dev/null)" ]] || return 0
    rm -rf "$PREVIOUS"
    if ! docker image inspect ade-agent ade-proxy > /dev/null 2>&1; then
        echo "쓰던 image가 지워져 돌아올 버전을 남기지 않습니다."
        return
    fi
    install -d -m 700 "$PREVIOUS"
    cp "$HOME_DIR/server.jar" "$PREVIOUS/server.jar"
    docker tag ade-agent ade-agent:previous
    docker tag ade-proxy ade-proxy:previous
    echo "$commit" > "$PREVIOUS/commit"
}

main "$@"
