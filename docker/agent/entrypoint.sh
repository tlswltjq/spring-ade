#!/bin/sh
# volume에서 다음 작업이 함께 쓸 것만 남기고 지운다. 로그인 정보, 받은 의존성과 Gradle이다.
# 앞선 작업의 agent가 남긴 설정이나 지시(예: init.gradle, rules)가 다음 작업에 적용되지 않게 한다.
find "$CLAUDE_CONFIG_DIR" -mindepth 1 -maxdepth 1 \
    ! -name .credentials.json ! -name .claude.json -exec rm -rf {} +
# gradle.properties와 init.d는 서버가 읽기 전용으로 연결한다.
find "$GRADLE_USER_HOME" -mindepth 1 -maxdepth 1 \
    ! -name caches ! -name wrapper ! -name gradle.properties ! -name init.d -exec rm -rf {} +
exec "$@"
