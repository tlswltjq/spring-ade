# 체험에만 쓰는 image. 서버와 가짜 GitHub가 함께 쓴다. 가짜 agent의 image에 넣을 파일도 들어 있다.
FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY gradlew build.gradle.kts settings.gradle.kts gradle.properties ./
COPY gradle gradle
COPY src/main src/main
COPY src/demo src/demo
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar demoGitHub \
    && cp build/libs/spring-ade-*.jar /ade.jar

# agent의 container에 필요한 것은 bash와 가짜 claude뿐이다.
FROM bash:5.3@sha256:86e6fc84d9b6aee1501da6eeaf3b5c89b7c3dc2b57de12fa4c642d02f8b66fd1 AS agent
COPY src/test/resources/fake-claude/claude /usr/local/bin/claude
COPY demo/agent/work.sh /opt/demo/work.sh
RUN chmod +x /usr/local/bin/claude && ln -s /usr/local/bin/bash /bin/bash && mkdir -p /home/agent /workspace

FROM docker:29-cli@sha256:cc8dfc3346c62e18fef4a763004e6a4a09edbe23c2796b5a531bc416fea27439 AS docker

FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d
RUN apt-get update \
    && apt-get install -y --no-install-recommends git \
    && rm -rf /var/lib/apt/lists/*
COPY --from=docker /usr/local/bin/docker /usr/local/bin/docker
COPY --from=agent / /agent-image
COPY --from=build /ade.jar /app/ade.jar
COPY --from=build /src/build/demo-github /app/github
COPY demo/sample /app/sample
COPY demo/settings.yml /app/ade-local.yml
COPY demo/start.sh /app/
WORKDIR /app
ENV LANG=C.UTF-8
