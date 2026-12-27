#!/bin/bash
# 저장소마다 적은 설치 명령(ade.repositories의 setup)을 실행한다. 서버가 작업보다 먼저 이 image의 container에서 root로 부르고, 끝난 container를 남겨 다음부터 쓴다(DockerEnvironments).
# 저장소의 코드와 token은 여기에 없다. 밖으로 나가는 길은 막지 않는다.
set -euo pipefail
# 둘을 따로 보내면 Docker가 차례를 지키지 않아, 실패한 이유가 엉뚱한 줄 뒤에 보인다.
exec 2>&1

# mise로 설치한 것은 홈 폴더 밖에 둔다. 설정과 cache도 여기에만 있어, 대상 저장소의 mise 설정을 읽는 일이 없다.
export MISE_DATA_DIR=/opt/mise MISE_CONFIG_DIR=/opt/mise/config MISE_CACHE_DIR=/tmp/mise/cache MISE_STATE_DIR=/tmp/mise/state MISE_YES=1
export DEBIAN_FRONTEND=noninteractive
cd /tmp
# 설치한 언어를 다음 줄에서 바로 쓸 수 있게 한다. 가운데는 mise를 받아 두는 곳이다. 그 언어들의 명령(shims)은 PATH에서 먼저 찾은 mise로 이어지는데, bin/mise로 이어지면 돌지 않는다.
PATH=$MISE_DATA_DIR/shims:/tmp/mise/package/bin:/opt/setup/bin:$PATH bash -euo pipefail -c "$1" < /dev/null

# mise로 설치한 언어의 PATH, JAVA_HOME 같은 것. container를 시작할 때 읽는다(entrypoint.sh).
if [[ -f $MISE_CONFIG_DIR/config.toml ]]; then
    /opt/setup/bin/mise env --shell bash > /opt/setup/environment
    . /opt/setup/environment
fi
if command -v node > /dev/null; then
    # 저장소가 정한 버전의 pnpm과 yarn을 쓰게 한다. Node 25부터는 들어 있지 않다.
    # 설치 명령이 직접 설치한 것은 그대로 둔다.
    for tool in pnpm yarn; do
        if command -v corepack > /dev/null && ! command -v $tool > /dev/null; then corepack enable $tool; fi
    done
    # 설치하면서 compile하는 라이브러리의 header를 nodejs.org에서 받지 않게, node-gyp가 받아 두는 자리에 둔다. 11은 그 폴더의 형식의 번호다.
    include=$(dirname "$(dirname "$(readlink -f "$(command -v node)")")")/include
    if [[ -d $include/node ]]; then
        headers=$HOME/.cache/node-gyp/$(node --version | tr -d v)
        mkdir -p "$headers"
        ln -sfn "$include" "$headers/include"
        echo 11 > "$headers/installVersion"
    fi
fi

# 받아 둔 것의 폴더에는 volume을 연결한다. root가 만든 것이 남으면 agent가 쓰지 못한다.
rm -rf "$HOME/.downloads" "$HOME/.gradle/caches" "$HOME/.gradle/wrapper" /tmp/* /var/lib/apt/lists/*
mkdir -p "$HOME/.downloads" "$HOME/.gradle/caches" "$HOME/.gradle/wrapper"
# agent는 다른 사용자로 돈다. 고쳐도 그 container와 함께 사라진다.
chmod -R a+rwX "$HOME"
if [[ -d $MISE_DATA_DIR ]]; then chmod -R a+rwX "$MISE_DATA_DIR"; fi
