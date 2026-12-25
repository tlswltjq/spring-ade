#!/usr/bin/env bash
# create.sh로 만든 서버에 들어간다. Cloud Shell의 Network를 spring-ade의 VCN으로 바꾼 뒤에 실행한다.
set -euo pipefail

KEY=$HOME/.ssh/spring-ade
# main.tf의 private_ip와 같다.
HOST=ubuntu@10.77.0.10

[[ -f $KEY ]] || { echo "SSH key가 없습니다: $KEY. create.sh를 실행한 Cloud Shell에서 실행합니다." >&2; exit 1; }
# 설치가 끝날 때까지 기다린 뒤에 terminal을 준다.
# shellcheck disable=SC2016
ssh -t -i "$KEY" -o UserKnownHostsFile="$KEY.known_hosts" -o StrictHostKeyChecking=accept-new -o ConnectTimeout=15 -o ServerAliveInterval=30 "$HOST" '
    if ! command -v ade > /dev/null; then echo "설치하는 중입니다. 10분쯤 걸립니다. 창을 닫아도 설치는 계속됩니다."; fi
    if cloud-init status --wait > /dev/null || command -v ade > /dev/null; then
        ade
    else
        echo "설치하지 못했습니다. 이유는 sudo tail -n 50 /var/log/cloud-init-output.log에 있습니다."
        echo "다시 하려면 아래를 실행합니다."
        echo "curl -fsSL https://raw.githubusercontent.com/tlswltjq/spring-ade/main/deploy/install.sh | sudo bash"
    fi
    exec bash -l' && status=0 || status=$?
# 255는 ssh가 연결하지 못했거나 끊긴 것이다. 나머지는 사람이 마지막에 친 명령의 결과다.
if [[ $status -eq 255 ]]; then
    echo "연결하지 못했거나 끊겼습니다. Cloud Shell의 Network가 spring-ade로 연결됐는지 봅니다. 방금 만들었으면 1분 뒤에 다시 합니다." >&2
    exit 1
fi
