#!/usr/bin/env bash
# Ubuntu 24.04나 20.04 서버(x86이나 ARM)를 ADE를 켤 수 있는 상태로 만든다. 다시 실행하면 최신 release로 올린다.
#   curl -fsSL https://raw.githubusercontent.com/tlswltjq/spring-ade/main/deploy/install.sh | sudo bash
# token은 다루지 않는다. 설치한 뒤에 sudo ade setup이 묻는다.
set -euo pipefail

REPO=${ADE_REPO:-https://github.com/tlswltjq/spring-ade.git}
# release 대신 설치할 branch나 태그. 아직 release가 아닌 것을 시험할 때 적는다.
REF=${ADE_REF:-}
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

install_packages() {
    step "필요한 프로그램"
    local packages=(ca-certificates curl git jq nano python3 openjdk-21-jdk-headless w3m)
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
}

clone() {
    step "사용자 ade와 저장소"
    id ade > /dev/null 2>&1 || useradd --create-home --shell /bin/bash ade
    chmod 750 "$HOME_DIR"
    # Docker를 쓸 수 있으면 root와 다름없다. ade로 도는 것은 ADE의 서버뿐이다. agent는 container 안에서 돈다.
    usermod -aG docker ade
    as_ade git clone "$REPO" "$DIR"
}

# 설치할 commit을 고른다. 지금 있는 파일은 바꾸지 않는다. $DIR 안에서 부른다.
choose() {
    local url tag ref current
    # 새 release를 만들면 그 태그도 함께 받는다.
    as_ade git fetch -q origin >&2 || fail "저장소를 받지 못했습니다. 조금 뒤에 다시 합니다."
    if [[ -n $REF ]]; then
        ref=$REF
    else
        # GitHub는 이 주소를 Latest로 표시한 release의 주소로 넘긴다.
        url=$(as_ade git remote get-url origin)
        url=$(curl -fsSL --retry 3 -m 60 -o /dev/null -w '%{url_effective}' "${url%.git}/releases/latest") \
            || fail "최신 release를 알아내지 못했습니다. 바꾼 것은 없습니다. 조금 뒤에 다시 합니다."
        [[ $url =~ /releases/tag/(v[0-9]+\.[0-9]+\.[0-9]+)$ ]] \
            || fail "아직 release가 없습니다. main에 병합하면 CI가 통과한 뒤에 생깁니다. 조금 뒤에 다시 합니다."
        tag=${BASH_REMATCH[1]}
        ref=+refs/tags/$tag:refs/tags/$tag
    fi
    as_ade git fetch -q origin "$ref" >&2 || fail "저장소에서 ${tag:-$REF}을(를) 받지 못했습니다."
    CHOSEN=$(as_ade git rev-parse --verify 'FETCH_HEAD^{commit}')
    # 그 전의 script는 고른 commit이 아니라 main을 받으려 한다. 그것이 $DIR 에 남으면 다음 업데이트도 하지 못한다.
    as_ade git grep -q 'install.sh chosen' "$CHOSEN" -- deploy/install.sh \
        || fail "${tag:-$REF}은(는) release로 올리는 방식이 생기기 전의 것이라 설치하지 못합니다. main을 합친 뒤 다시 합니다."
    # DB의 모양은 앞으로만 바뀐다. 전의 코드로는 서버가 켜지지 않을 수 있다.
    current=$(cat "$HOME_DIR/server.commit" 2> /dev/null || true)
    if [[ -n $current && $current != "$CHOSEN" ]] && as_ade git merge-base --is-ancestor "$CHOSEN" "$current"; then
        fail "지금 버전이 ${tag:-$REF}보다 새것이라 바꾸지 않습니다. 올리기 전의 버전으로 돌아가려면 sudo ade rollback을 씁니다."
    fi
}

# 고른 commit으로 저장소의 파일을 바꾼다. branch는 그대로 둔다. release를 모르는 버전으로 돌아갔을 때 그 버전의 ade update가 git pull을 한다.
check_out() {
    # GitHub에 없는 commit은 옮기고 나면 찾기 어렵다. 시험하려고 받은 것은 GitHub에서 지워졌어도 여기서 만든 것이 아니다.
    [[ -z $(as_ade git rev-list -n 1 HEAD --not --remotes --tags --glob='refs/ade/*' "$CHOSEN") ]] \
        || fail "$DIR 에 GitHub에 없는 commit이 있어 바꾸지 않습니다. 다른 곳에 옮긴 뒤 다시 합니다."
    # 시각만 바뀐 파일을 고친 것으로 보지 않게 한다.
    as_ade git update-index -q --refresh > /dev/null || true
    [[ -z $REF ]] || as_ade git update-ref "refs/ade/$CHOSEN" "$CHOSEN"
    as_ade git reset -q --keep "$CHOSEN" || fail "저장소에 고친 파일이 있어 바꾸지 못했습니다. $DIR 에서 git status를 봅니다."
}

# 내려받다 끊긴 script가 반만 실행되지 않게 전부 읽은 뒤 맨 아래에서 부른다.
main() {
    [[ $EUID -eq 0 ]] || fail "root로 실행합니다: sudo bash"
    # 남겨 둔 버전과 되살리던 백업을 새것으로 바꾸게 된다.
    [[ ! -f $PREVIOUS/rolling ]] || fail "올리기 전의 버전으로 돌아가다 멈췄습니다. sudo ade rollback을 다시 합니다."
    [[ ! -f $HOME_DIR/backups/restoring ]] || fail "기록을 되살리다 멈췄습니다. sudo ade restore를 끝까지 합니다."
    . /etc/os-release
    [[ $ID == ubuntu && $VERSION_ID =~ ^(24|20)\.04$ ]] || fail "Ubuntu 24.04와 20.04에서만 확인했습니다. 이 서버는 $PRETTY_NAME 입니다."
    cd /

    # ade update가 올릴 것이 있는지 먼저 본다.
    if [[ ${1:-} == choose ]]; then
        cd "$DIR"
        choose
        echo "$CHOSEN"
        return
    fi
    # 새 버전은 그 버전의 script로 설치한다. 지금 이 script는 main이나 전의 버전에 있던 것이다.
    if [[ ${1:-} != chosen ]]; then
        if [[ ! -d $DIR ]]; then
            install_packages
            clone
        fi
        cd "$DIR"
        choose
        check_out
        exec bash deploy/install.sh chosen
    fi

    install_packages
    step "$(as_ade git -C "$DIR" describe --tags --always) 설치"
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
