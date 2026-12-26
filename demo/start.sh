#!/usr/bin/env bash
# 체험용 서버를 켠다. 껐다 켤 때도 이대로 다시 돈다.
# 진짜 ADE를 켤 때 사람이 한 번 하는 준비(docker/compose.yml, 에이전트 등록)를 가짜 agent로 대신한다. 여기의 docker는 체험 안에 따로 도는 것이다(DOCKER_HOST).
set -euo pipefail

tar -C /agent-image -c . | docker import \
    --change 'ENV PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin' \
    --change 'ENV HOME=/home/agent' \
    --change 'ENV FAKE_CLAUDE_SCRIPT=/opt/demo/work.sh' \
    --change 'WORKDIR /workspace' \
    - ade-agent > /dev/null

# 서버는 agent의 network가 밖으로 막혀 있고 proxy가 있는지 확인한 뒤에 뜬다. 가짜 agent는 밖으로 나갈 일이 없어, proxy의 자리에는 아무 데도 이어 주지 않는 container를 둔다.
if ! docker container inspect ade-proxy > /dev/null 2>&1; then
    docker network create --internal --opt com.docker.network.bridge.gateway_mode_ipv4=isolated ade-agent > /dev/null
    docker run --detach --init --name ade-proxy --network ade-agent --restart always ade-agent sleep infinity > /dev/null
fi

# 서버가 뜨면 에이전트를 등록한다. 내용이 같으면 다시 보내도 버전이 늘지 않는다.
(
    until curl --fail --silent --output /dev/null -X PUT localhost:8080/agents/fake-agent -H 'Content-Type: application/json' \
        -d '{"model": "fake-model", "resources": ["fake-subscription"], "role": "체험에만 쓰는 가짜 agent다.", "timeLimitMinutes": 5}'; do
        sleep 1
    done
) &

exec java -jar ade.jar
