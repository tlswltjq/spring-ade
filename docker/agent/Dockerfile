# agent가 도는 환경. 실행 시도마다 이 image로 container를 새로 띄운다.
# 언어는 JDK만 있다. ADE의 도구(codex, test-database)도 이것으로 돈다. 다른 것은 저장소마다 설치한다(setup/run.sh).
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

FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d
RUN apt-get update \
    # 뒤의 셋은 compile해서 설치하는 라이브러리가 쓴다. node-gyp가 Python으로 돈다.
    && apt-get install -y --no-install-recommends git g++ make python3 \
    && rm -rf /var/lib/apt/lists/*
# npm package에 든 실행 파일은 혼자 돈다. Node.js는 넣지 않는다.
COPY --from=claude /usr/local/lib/node_modules/@anthropic-ai/claude-code/bin/claude.exe /usr/local/bin/claude
COPY managed-settings.json /etc/claude-code/managed-settings.json
COPY --from=codex /opt/codex /opt/codex
COPY codex/config.toml codex/requirements.toml /etc/codex/
COPY codex/AllowTools.java /tmp/codex-hooks/
RUN ln -s /opt/codex/bin/codex /usr/local/bin/codex \
    # 실행만 되고 읽을 수 없게 둔다. 그러면 kernel이 이 process의 memory와 환경 변수(/proc/<pid>/mem, environ)를 같은 사용자의 다른 process에 열어 주지 않는다.
    # ChatGPT 구독으로 실행할 때 접근 token은 codex의 memory에만 있다(CodexCliAgentRunner). agent가 실행한 명령이 그것을 읽지 못하게 한다.
    # 소유자(root)의 읽기 권한도 뺀다. container가 root로 돌아도 권한(capability)을 모두 뺐으므로 읽지 못한다.
    # codex가 띄우는 codex-code-mode-host도 같게 둔다. 지금은 token을 넘겨받지 않지만, 넘겨받게 바뀌어도 읽히지 않게 한다.
    && chmod 0111 /opt/codex/bin/* \
    && javac -encoding UTF-8 -d /etc/codex/hooks /tmp/codex-hooks/AllowTools.java \
    && rm -r /tmp/codex-hooks
COPY --from=mysql /opt/mysql /opt/mysql
COPY test-database/TestDatabases.java test-database/entrypoint.sh /opt/test-database/
RUN javac -encoding UTF-8 -d /opt/test-database /opt/test-database/TestDatabases.java

# 서버를 실행한 사용자의 번호로 돌아서(DockerAgentContainers) 어떤 번호든 홈 폴더에 쓸 수 있어야 한다.
# Gradle의 caches와 wrapper, 다른 도구가 받은 것을 두는 .downloads에는 volume을 연결한다. 처음 연결할 때 이 권한을 물려받는다.
RUN mkdir -p /home/agent/.claude /home/agent/.codex /home/agent/.gradle/caches /home/agent/.gradle/wrapper /home/agent/.m2 /home/agent/.downloads /home/agent/.config/pnpm /workspace \
    # pnpm은 정하지 않으면 작업 공간에 받는다. yarn은 1과 2부터가 다른 파일을 읽고, 2부터는 HTTPS_PROXY를 읽지 않는다.
    && echo 'store-dir=/home/agent/.downloads/pnpm' > /home/agent/.config/pnpm/rc \
    && echo 'storeDir: /home/agent/.downloads/pnpm' > /home/agent/.config/pnpm/config.yaml \
    && echo 'cache-folder "/home/agent/.downloads/yarn"' > /home/agent/.yarnrc \
    && printf '%s\n' 'globalFolder: /home/agent/.downloads/yarn-berry' 'httpProxy: "${HTTP_PROXY:-}"' 'httpsProxy: "${HTTPS_PROXY:-}"' 'enableTelemetry: false' > /home/agent/.yarnrc.yml \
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
# 저장소마다 설치하는 언어의 것. 받은 것을 .downloads에 두고, agent의 container에서 바뀐 사용자와 proxy로도 돌게 한다. 그 언어가 없으면 아무도 읽지 않는다.
ENV npm_config_cache=/home/agent/.downloads/npm \
    npm_config_update_notifier=false \
    COREPACK_HOME=/home/agent/.downloads/corepack \
    # yarn 2부터는 다른 주소에서 받는다. npm registry에 있는 같은 것을 받게 한다.
    COREPACK_NPM_REGISTRY=https://registry.npmjs.org \
    COREPACK_ENABLE_DOWNLOAD_PROMPT=0 \
    # package.json에 쓴 버전을 적어 넣지 않게 한다. 그대로 PR에 들어간다.
    COREPACK_ENABLE_AUTO_PIN=0 \
    # Node의 fetch는 HTTPS_PROXY를 읽지 않는다. corepack이 이것으로 받는다.
    NODE_USE_ENV_PROXY=1 \
    # pip은 홈 폴더에 설치한다. 거기의 명령을 바로 쓸 수 있게 한다.
    PATH=/home/agent/.local/bin:$PATH \
    PIP_CACHE_DIR=/home/agent/.downloads/pip \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    UV_CACHE_DIR=/home/agent/.downloads/uv \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    # .gitignore가 없는 저장소의 PR에 __pycache__가 들어가지 않게 한다.
    PYTHONDONTWRITEBYTECODE=1 \
    # Maven이 받는 라이브러리의 자리는 서버가 settings.xml에 적는다. 이것은 wrapper가 받는 Maven의 자리다.
    MAVEN_USER_HOME=/home/agent/.downloads/maven \
    GOMODCACHE=/home/agent/.downloads/go-mod \
    GOCACHE=/home/agent/.downloads/go-build
COPY setup /opt/setup
COPY no-input.sh /opt/no-input.sh
WORKDIR /workspace
RUN claude --version && codex --version
ENTRYPOINT ["/opt/test-database/entrypoint.sh"]
