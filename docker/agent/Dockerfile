# agent가 도는 환경. 실행 시도마다 이 image로 container를 새로 띄운다.
FROM node:22-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e AS claude
# 버전을 올릴 때는 RealClaudeTest로 인자와 출력 형식을, 실제 token으로 구독 인증을 확인한다.
RUN npm install -g @anthropic-ai/claude-code@2.1.357

FROM node:22-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e AS codex
# 버전을 올릴 때는 RealCodexTest로 주고받는 형식과 막는 설정을 확인한다.
RUN npm install -g @openai/codex@0.180.0 \
    # CPU마다 폴더의 이름이 다르다. 음성 기능은 쓰지 않는다.
    && mv /usr/local/lib/node_modules/@openai/codex/node_modules/@openai/codex-linux-*/vendor/* /opt/codex \
    && rm -rf /opt/codex/codex-resources/voice

FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d
RUN apt-get update \
    && apt-get install -y --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*
# npm package에 든 실행 파일은 혼자 돈다. Node.js는 넣지 않는다.
COPY --from=claude /usr/local/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe /usr/local/bin/claude
COPY managed-settings.json /etc/claude-code/managed-settings.json
COPY --from=codex /opt/codex /opt/codex
COPY codex/config.toml codex/requirements.toml /etc/codex/
COPY codex/AllowTools.java /tmp/codex-hooks/
RUN ln -s /opt/codex/bin/codex /usr/local/bin/codex \
    && javac -encoding UTF-8 -d /etc/codex/hooks /tmp/codex-hooks/AllowTools.java \
    && rm -r /tmp/codex-hooks

# 서버를 실행한 사용자의 번호로 돌아서(DockerAgentContainers) 어떤 번호든 홈 폴더에 쓸 수 있어야 한다.
# Gradle의 caches와 wrapper에는 volume을 연결한다. 처음 연결할 때 이 권한을 물려받는다.
RUN mkdir -p /home/agent/.claude /home/agent/.codex /home/agent/.gradle/caches /home/agent/.gradle/wrapper /workspace \
    && chmod -R 0777 /home/agent \
    # 작업 공간의 주인이 container의 사용자와 다르게 보이는 환경(Docker Desktop)에서도 git을 쓰게 한다.
    && git config --system --add safe.directory '*'

ENV LANG=C.UTF-8 \
    HOME=/home/agent \
    GRADLE_USER_HOME=/home/agent/.gradle \
    CLAUDE_CONFIG_DIR=/home/agent/.claude \
    CODEX_HOME=/home/agent/.codex \
    DISABLE_AUTOUPDATER=1 \
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1
WORKDIR /workspace
RUN claude --version && codex --version
ENTRYPOINT []
