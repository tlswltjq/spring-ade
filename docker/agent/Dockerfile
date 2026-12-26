# agent가 도는 환경. 실행 시도마다 이 image로 container를 새로 띄운다.
# 실행 환경(ade.repositories의 runtime)마다 하나다. 무엇을 만들지는 docker/compose.yml의 target이 고른다: java(ade-agent), node, python
FROM node:22-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e AS claude
# 버전을 올릴 때는 RealClaudeTest로 인자와 출력 형식을, 실제 token으로 구독 인증을 확인한다.
RUN npm install -g @anthropic-ai/claude-code@2.1.357

FROM node:22-slim@sha256:c88745c2d38bc82ba20d2bdfdb18423b1d2b8968dbcfc6dbae140044ed14b31e AS codex
# 버전을 올릴 때는 RealCodexTest로 주고받는 형식과 막는 설정을 확인한다.
RUN npm install -g @openai/codex@0.180.0 \
    # CPU마다 폴더의 이름이 다르다. 음성 기능은 쓰지 않는다.
    && mv /usr/local/lib/node_modules/@openai/codex/node_modules/@openai/codex-linux-*/vendor/* /opt/codex \
    && rm -rf /opt/codex/codex-resources/voice

# 테스트가 띄우는 DB. 대상 저장소의 CI가 mysql:8.4를 새로 받으면 뒤의 숫자는 다를 수 있다.
FROM mysql:8.4@sha256:40cbe63f35f4ebcf8261d4bf3eceabce8a7d0043fef38b36315206a0c91a60ea AS mysql
COPY test-database/export.sh /tmp/
RUN /tmp/export.sh

# Node와 Python은 공식 image에서 옮긴다. glibc가 아래의 Ubuntu보다 오래된 image라야 돈다.
FROM node:24-slim@sha256:57701ab7c5e907b8a28c043c4ae5dad66156fc2016bc05602f07d688cf2c0202 AS node-files
# pnpm과 yarn은 저장소가 정한 버전을 corepack이 받아 온다.
RUN corepack enable

FROM python:3.14-slim-bookworm@sha256:4d84f2ac464feeb211ba2fdc3e8766446938404b01ab71b16171404119d20b85 AS python-files
RUN pip install --no-cache-dir --root-user-action=ignore uv==0.14.0

FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS java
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
COPY --from=mysql /opt/mysql /opt/mysql
COPY test-database/TestDatabases.java test-database/entrypoint.sh /opt/test-database/
RUN javac -encoding UTF-8 -d /opt/test-database /opt/test-database/TestDatabases.java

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
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 \
    # Testcontainers가 읽는다. 진짜 Docker가 아니라 container 안의 TestDatabases다.
    DOCKER_HOST=tcp://127.0.0.1:2375
WORKDIR /workspace
RUN claude --version && codex --version
ENTRYPOINT ["/opt/test-database/entrypoint.sh"]

# Node와 Python에서 함께 쓰는 것. compile해서 설치하는 라이브러리를 위한 도구와, 받은 것을 남기는 폴더다.
FROM java AS native
RUN apt-get update \
    && apt-get install -y --no-install-recommends g++ make \
    && rm -rf /var/lib/apt/lists/* \
    # 여기에 volume을 연결한다. 처음 연결할 때 이 권한을 물려받는다.
    && mkdir -m 0777 /home/agent/.downloads

FROM native AS node
# node-gyp가 Python으로 돈다.
RUN apt-get update \
    && apt-get install -y --no-install-recommends python3 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=node-files /usr/local/ /usr/local/
# compile할 때 쓰는 header를 nodejs.org에서 받지 않게, node-gyp가 받아 두는 자리에 미리 둔다. 11은 그 폴더의 형식의 번호다.
RUN headers="/home/agent/.cache/node-gyp/$(node --version | tr -d v)" \
    && mkdir -p "$headers" \
    && ln -s /usr/local/include "$headers/include" \
    && echo 11 > "$headers/installVersion" \
    # 받은 것을 둘 곳. pnpm은 정하지 않으면 작업 공간에 둔다. yarn은 1과 2부터가 다른 파일을 읽고, 2부터는 HTTPS_PROXY를 읽지 않는다.
    && mkdir -p /home/agent/.config/pnpm \
    && echo 'store-dir=/home/agent/.downloads/pnpm' > /home/agent/.config/pnpm/rc \
    && echo 'storeDir: /home/agent/.downloads/pnpm' > /home/agent/.config/pnpm/config.yaml \
    && echo 'cache-folder "/home/agent/.downloads/yarn"' > /home/agent/.yarnrc \
    && printf '%s\n' 'globalFolder: /home/agent/.downloads/yarn-berry' 'httpProxy: "${HTTP_PROXY:-}"' 'httpsProxy: "${HTTPS_PROXY:-}"' 'enableTelemetry: false' > /home/agent/.yarnrc.yml \
    && chmod -R 0777 /home/agent/.cache /home/agent/.config
ENV npm_config_cache=/home/agent/.downloads/npm \
    npm_config_update_notifier=false \
    COREPACK_HOME=/home/agent/.downloads/corepack \
    # yarn 2부터는 다른 주소에서 받는다. npm registry에 있는 같은 것을 받게 한다.
    COREPACK_NPM_REGISTRY=https://registry.npmjs.org \
    COREPACK_ENABLE_DOWNLOAD_PROMPT=0 \
    # package.json에 쓴 버전을 적어 넣지 않게 한다. 그대로 PR에 들어간다.
    COREPACK_ENABLE_AUTO_PIN=0 \
    # Node의 fetch는 HTTPS_PROXY를 읽지 않는다. corepack이 이것으로 받는다.
    NODE_USE_ENV_PROXY=1
RUN node --version && npm --version && claude --version && codex --version

FROM native AS python
RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        libbz2-1.0 libdb5.3t64 libffi8 libgdbm6t64 liblzma5 libncursesw6 libreadline8t64 libsqlite3-0 libssl3t64 libuuid1 libzstd1 tzdata \
    && rm -rf /var/lib/apt/lists/*
COPY --from=python-files /usr/local/ /usr/local/
# pip은 홈 폴더에 설치한다. 거기의 명령을 바로 쓸 수 있게 한다.
ENV PATH=/home/agent/.local/bin:$PATH \
    PIP_CACHE_DIR=/home/agent/.downloads/pip \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    UV_CACHE_DIR=/home/agent/.downloads/uv \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    # .gitignore가 없는 저장소의 PR에 __pycache__가 들어가지 않게 한다.
    PYTHONDONTWRITEBYTECODE=1
RUN ldconfig && python --version && claude --version && codex --version

# target을 적지 않고 만들면 Java다.
FROM java
