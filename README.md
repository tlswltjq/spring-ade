# spring-ade

AI coding agent에 개발 작업을 맡기고, 그 실행을 끝까지 관리하는 서버다. 저장소와 이슈 번호를 받아 작업을 만들고, 별도 worktree에서 agent를 실행하고, PR을 열고, 사용한 token을 기록한다.

지금은 작업을 접수하고 조회하는 데까지 된다. 접수한 작업을 실행하는 worker는 아직 없다.

## 정한 것

결정과 이유는 [#1](https://github.com/tlswltjq/spring-ade/issues/1)에 있다.

- Spring Boot 서버 하나와 MySQL 8.4다. queue는 DB table로 만든다.
- 첫 목표는 `POST /tasks`에 저장소와 이슈 번호를 넣으면 PR이 열리고 token이 기록되는 것이다.
- 첫 agent는 Claude Code(`claude -p`)다. agent는 worktree의 파일만 고치고, commit, push, PR 생성은 서버가 한다.
- agent에는 worktree 안의 파일 수정과 정해 둔 명령만 허용한다.
- 서버가 실행 중에 죽은 작업은 재시작 때 `FAILED`로 표시한다. 자동 복구는 다음 단계에서 정한다.

## 실행

JDK 21과 MySQL 8.4가 필요하다. 서버는 agent에 로그인된 본인 컴퓨터에서 실행하고, `127.0.0.1`에서만 요청을 받는다.

```
SPRING_DATASOURCE_URL=jdbc:mysql://localhost:3306/ade \
SPRING_DATASOURCE_USERNAME=<사용자> \
SPRING_DATASOURCE_PASSWORD=<비밀번호> \
./gradlew bootRun
```

DB 접속 정보처럼 이 컴퓨터에서만 쓰는 설정은 실행 위치의 `ade-local.yml`에 둘 수도 있다. 이 파일은 commit하지 않는다.

작업을 맡길 저장소는 `ade-local.yml`에 적는다. 여기에 없는 저장소의 작업은 받지 않는다. `base-branch`는 작업 branch를 따고 PR을 보낼 branch다.

```yaml
ade:
  repositories:
    - name: tlswltjq/esd-platform
      base-branch: rebuild
```

## API

```
curl -X POST localhost:8080/tasks -H 'Content-Type: application/json' \
  -d '{"repo":"tlswltjq/esd-platform","issue":531}'
curl localhost:8080/tasks/<id>
```

- 접수하면 201과 `QUEUED` 작업을 돌려준다. 같은 저장소와 이슈에 진행 중인 작업(`QUEUED`, `RUNNING`, `PUSHED`)이 있으면 새로 만들지 않고 200과 그 작업을 돌려준다.
- 끝난 작업(`PR_OPENED`, `FAILED`)만 있으면 새 작업을 만든다.
- 오류는 `application/problem+json`이고 종류는 `code`로 구분한다(`ErrorCode`).

## 코드 규칙

레이어는 `api`(Presentation), `application`(Business, 기능 하나에 class 하나, 공개 메서드는 `execute`), `domain`(Implement와 값, 예외), `storage`(Data Access)다. 위에서 아래로만, 건너뛰지 않고 참조한다. `LayerRulesTest`가 검사한다.

## 테스트

```
./gradlew test       # 전부. DB 테스트가 MySQL을 Docker 컨테이너로 띄운다.
./gradlew unitTest   # Docker가 없는 곳에서. DB 테스트(@Tag("db"))를 뺀다.
```
