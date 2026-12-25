#!/bin/bash
# 서버가 처음 켜질 때 root로 한 번 실행된다. 기록은 서버의 /var/log/cloud-init-output.log에 남는다.
set -euo pipefail
# 켜진 직후에는 network가 아직 안 될 때가 있다.
curl -fsSL --retry 10 --retry-all-errors --retry-delay 5 -o /root/ade-install.sh \
    https://raw.githubusercontent.com/tlswltjq/spring-ade/main/deploy/install.sh
bash /root/ade-install.sh
