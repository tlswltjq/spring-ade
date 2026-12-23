# agent가 도는 환경. 실행 시도마다 이 image로 container를 새로 띄운다.
FROM node:22-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e AS claude
# 버전을 올릴 때는 출력 형식과 구독 로그인이 그대로인지 확인한다(#5).
RUN npm install -g @anthropic-ai/claude-code@2.1.357

FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d
RUN apt-get update \
    && apt-get install -y --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*
# npm package에 든 실행 파일은 혼자 돈다. Node.js는 넣지 않는다.
COPY --from=claude /usr/local/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe /usr/local/bin/claude
COPY managed-settings.json /etc/claude-code/managed-settings.json
COPY --chmod=0755 entrypoint.sh /usr/local/bin/ade-entrypoint

# 서버를 실행한 사용자의 번호로 돌아서(DockerAgentContainers) 어떤 번호든 홈 폴더에 쓸 수 있어야 한다.
# volume은 처음 연결할 때 이 권한을 물려받는다.
RUN mkdir -p /home/agent/.claude /home/agent/.gradle /workspace \
    && chmod 0777 /home/agent /home/agent/.claude /home/agent/.gradle \
    # 작업 공간의 주인이 container의 사용자와 다르게 보이는 환경(Docker Desktop)에서도 git을 쓰게 한다.
    && git config --system --add safe.directory '*'

ENV LANG=C.UTF-8 \
    HOME=/home/agent \
    GRADLE_USER_HOME=/home/agent/.gradle \
    CLAUDE_CONFIG_DIR=/home/agent/.claude \
    DISABLE_AUTOUPDATER=1 \
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1
WORKDIR /workspace
RUN claude --version
ENTRYPOINT ["ade-entrypoint"]
