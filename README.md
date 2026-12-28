# spring-ade

GitHub 이슈에 `/ade`라고 댓글을 쓰면 AI coding agent(Claude Code, Codex)가 코드를 고쳐 PR을 열게 하고, 그 실행을 끝까지 관리하는 서버다. agent를 똑똑하게 만드는 것이 아니라, 오래 걸리고 자주 실패하는 agent의 실행을 책임진다.

- **격리해서 실행한다.** 시도마다 새 Docker container를 띄우고, 정해 둔 주소로만 나가게 한다. agent에는 GitHub token을 주지 않는다. push와 PR은 서버가 한다.
- **agent의 말을 믿지 않는다.** 테스트를 서버가 직접 돌리고, 통과한 것만 PR로 연다.
- **멈춰도 이어 간다.** 서버를 강제로 꺼도 다시 켜면 DB와 작업 공간을 보고 이어 간다. 같은 PR을 두 번 열지 않는다. 사용 한도에 걸리거나 GitHub에 닿지 않으면 기다렸다가 한다.
- **PR을 연 뒤에도 맡는다.** CI가 실패하면 고치고, PR에 댓글로 시킨 것을 한다. 켜 두면 작고 위험하지 않은 PR은 다른 에이전트가 리뷰한 뒤 스스로 병합하고 다음 작업을 시작한다.
- **쓴 것을 남긴다.** 시도마다 token과 추정 비용, 끝난 이유를 기록하고, 구독과 API key의 한도와 예산 안에서 나눠 쓴다.

![서버가 강제로 꺼진 시도를 남기고 새 시도로 PR을 연 뒤, CI 실패와 댓글로 시킨 것을 처리하고 병합된 작업의 화면. 체험의 가짜 자료다.](docs/images/task.png)

Kotlin, Spring Boot, MySQL로 만들었다. 지금까지는 가짜 agent와 가짜 GitHub로 확인했다. 실제 계정과 저장소로 끝까지 실행하는 확인([#7](https://github.com/tlswltjq/spring-ade/issues/7))은 아직 하지 않았다.

| 하려는 것 | 볼 곳 |
| --- | --- |
| token 없이 켜서 보기 | [체험하기](#체험하기) |
| 어떻게 만들었고 왜 그렇게 했는지 | [구조](docs/architecture.md) |
| 내 저장소에 실제로 쓰기 | [처음 켜는 순서](docs/running.md) |
| 설정과 동작 | 아래의 [실행](#실행)부터 |

## 체험하기

Docker만 있으면 된다. 계정과 token은 필요 없다. 서버, DB, agent를 띄우는 container는 진짜이고, **GitHub와 agent는 가짜다.** 가짜 agent는 모델을 부르지 않고 정해 둔 대로 파일을 고친다. 화면에 나오는 token과 비용도 가짜다.

```
git clone https://github.com/tlswltjq/spring-ade.git && cd spring-ade
docker compose -f demo/compose.yml up -d --build --wait
```

처음에는 image를 받고 만드느라 몇 분 걸린다. 끝나면 두 화면을 연다.

- 가짜 GitHub: http://localhost:8091
- ADE: http://localhost:8090

가짜 GitHub의 이슈를 열어 `/ade`라고 댓글을 쓰면 시작한다. 이슈마다 볼 수 있는 것이 다르다.

| 이슈 | 볼 수 있는 것 |
| --- | --- |
| #101 | PR을 열고, 실패한 CI를 고친다. PR에 `/ade`로 시작하는 댓글을 쓰면 그것도 한다. CI를 통과한 PR을 병합하면 작업이 끝난다 |
| #102 | 사용 한도에 걸린다. 30초 뒤의 초기화까지 기다렸다가 새 시도로 이어 간다 |
| #103 | agent가 틀리게 고치고도 다 했다고 말한다. 서버의 검증이 막고, 실패한 내용을 받아 이어서 고친 뒤에 PR을 연다 |

**서버를 강제로 꺼 보기.** #101을 맡기고 ADE의 화면이 "실행 중"일 때(20초쯤) 서버를 강제로 끝냈다가 켠다. 끊긴 시도가 "중단됨"으로 남고, 새 시도로 이어 간다. 실행 중에 연달아 세 번 끄면 작업을 `FAILED`로 끝낸다.

```
docker compose -f demo/compose.yml kill ade
docker compose -f demo/compose.yml start ade
```

다 보았으면 지운다. 기록은 남지 않는다. 처음부터 다시 볼 때도 지우고 새로 켠다. 받아 둔 `mysql:8.4`, `docker:29-dind` image와 build cache는 남는다.

```
docker compose -f demo/compose.yml down -v --rmi local
```

- port가 겹치면 `ADE_DEMO_PORT`와 `ADE_DEMO_GITHUB_PORT`를 환경 변수로 정해 켠다. 뒤의 명령에도 똑같이 넣는다. 켜 둔 채로 바꾸거나 새 버전으로 다시 켜면 처음부터 시작한다.
- agent의 container는 이 컴퓨터의 Docker가 아니라 체험 안에 따로 띄운 Docker에서 돈다. 그래서 `privileged` container를 하나 쓴다. 두 화면은 이 컴퓨터에서만 열린다.
- 이슈 [분석](#분석)은 체험에 없다.
- 체험의 설정과 가짜는 `demo/`와 `src/demo`에만 있고 서버의 jar에는 들어가지 않는다. 실제로 쓸 때는 아래의 [실행](#실행)을 따른다.

## 정한 것

결정과 이유, 바뀐 것은 [#1](https://github.com/tlswltjq/spring-ade/issues/1)과 그 댓글에 있다.

- Spring Boot 서버 하나와 MySQL 8.4다. queue는 DB table로 만든다.
- 첫 목표는 `POST /tasks`에 저장소와 이슈 번호를 넣으면 PR이 열리고 token이 기록되는 것이다.
- 작업 하나는 PR을 최대 하나 만든다. 이슈 하나에 작업이 여럿 붙을 수 있다.
- agent는 Claude Code(`claude -p`)나 Codex(`codex app-server`)다. Docker container 안에서 실행한다. agent는 파일만 고치고, commit, push, PR 생성은 서버가 한다.
- agent에는 작업 공간 안의 파일 수정과 정해 둔 명령만 허용한다.

## 실행

처음이면 [처음 켜는 순서](docs/running.md)를 따라 한다. Windows PC에서 준비하는 것부터 token을 만들고 첫 작업을 맡기기까지 적혀 있다.

늘 켜 두는 Ubuntu 서버가 있으면 [서버에 설치해 두기](docs/running.md#서버에-설치해-두기)의 두 명령으로 끝난다.

JDK 21, Docker 28 이상, git이 필요하다. 서버는 본인 컴퓨터에서 실행하고, `127.0.0.1`에서만 요청을 받는다. Linux에서는 locale이 UTF-8이어야 한다(예: `LANG=C.UTF-8`). 아니면 Java가 한글이 든 파일 이름을 다루지 못한다.

```
docker compose -f docker/compose.yml build agent proxy # agent가 도는 image와 proxy
docker compose -f docker/compose.yml up -d --wait      # MySQL 8.4와 proxy
cp ade-local.example.yml ade-local.yml && chmod 600 ade-local.yml   # 저장소와 token을 채운다
./gradlew preflight                                    # 빠지거나 잘못된 것을 모두 찾는다
./gradlew bootRun
```

- `preflight`는 서버와 같은 설정을 읽고 설정, 이 컴퓨터, DB, Docker, GitHub 권한, API key를 확인한다. 문제마다 고치는 방법을 적고, 하나라도 실패하면 exit 1이다. 서버가 쓸 port(`server.port`)가 이미 쓰이고 있으면 켜 둔 ADE일 수 있어 주의로만 알린다. agent의 container를 하나 띄워 격리와 파일 권한도 본다. 돈이 드는 요청은 보내지 않고 GitHub에 아무것도 만들지 않는다. 구독의 token은 모양만 본다. 서버를 켠 채로 실행해도 된다.

- 이 컴퓨터에서만 쓰는 설정은 실행 위치의 `ade-local.yml`에 둔다. 이 파일은 commit하지 않는다. [`ade-local.example.yml`](ade-local.example.yml)이 그 예시다. 환경 변수로 넣어도 된다(예: `SPRING_DATASOURCE_PASSWORD`). `ade` 아래에 서버가 읽지 않는 이름이 있으면 오타로 보고 서버가 뜨지 않는다. 시간과 크기를 단위 없이 적어도 뜨지 않는다. `30s`, `15m`, `2h`, `5GB`처럼 적는다. 0은 단위가 없어도 된다. 환경 변수와 JVM의 system property의 이름은 확인하지 않는다.
- MySQL은 `127.0.0.1:3307`에서만 받고, 자료는 volume `ade_db`에 남는다. port가 겹치면 `docker/.env`에 `ADE_DB_PORT=3317`처럼 적고 `ade-local.yml`의 주소도 고친다. `docker compose -f docker/compose.yml down`에 `-v`를 붙이면 작업의 기록이 모두 지워진다.
- 직접 설치한 MySQL 8.4를 쓰려면 proxy만 띄우고(`up -d --wait proxy`), `ade-local.yml`에 그 접속 정보를 적는다.

agent를 실행하려면 아래의 [worker](#worker) 설정과 [실행할 환경](#agent를-실행할-환경)도 필요하다. 준비되지 않았으면 서버가 뜨지 않는다. 작업을 접수하고 조회하기만 하려면 `ade.worker.enabled`를 `false`로 둔다.

작업을 맡길 저장소는 `ade-local.yml`에 적는다. 여기에 없는 저장소의 작업은 받지 않는다. `base-branch`는 작업 branch를 따고 PR을 보낼 branch다. Java 21과 Gradle 말고 다른 것을 쓰는 저장소는 [실행 환경](#실행-환경)도 적는다.

```yaml
ade:
  repositories:
    - name: owner/name
      base-branch: main
    - name: owner/web
      base-branch: main
      default-agent: web-frontend   # 에이전트를 적지 않은 이 저장소의 작업을 맡을 에이전트. 없으면 ade.default-agent다.
```

## worker

기다리는 작업을 오래된 것부터 꺼내 실행한다. `concurrency`만큼 함께 실행한다. 쓸 자원의 자리나 예산이 없는 작업은 기다리게 두고, 실행할 수 있는 뒤의 작업을 먼저 꺼낸다. agent를 한 번 실행할 때마다 table `task_attempt`에 한 행이 남는다.

```yaml
ade:
  worker:
    enabled: true     # 기본값이다. false면 접수와 조회만 한다.
    concurrency: 1    # 이 서버가 함께 실행하는 작업의 수. 기본값이다. 자원마다의 동시 실행 수도 넘지 않는다.
    interval: 1s      # 작업 하나를 꺼내 본 뒤 쉬는 시간. 기본값이다.
    max-interruptions: 3     # agent를 실행하는 중에 서버가 연달아 이만큼 멈춘 작업은 FAILED로 끝낸다. 기본값이다.
    outage-limit: 2h  # GitHub나 DB, 라이브러리를 받는 곳에 닿지 않을 때 기다리는 시간. 넘으면 하던 작업을 FAILED로 끝낸다. 기본값이다.
    min-free-disk: 5GB  # 디스크에 이보다 적게 남으면 새 작업과 분석을 시작하지 않는다. 기본값이다. 0B면 보지 않는다.
  resources:                  # 아래의 "자원"
    - name: claude-main
      type: claude-subscription
      credential: <token>
  default-agent: kotlin-backend   # 작업에 에이전트를 적지 않았을 때 맡을 에이전트. 아래의 "에이전트"
  default-analyst: issue-analyst  # 이슈의 댓글로 시작한 분석을 맡을 에이전트. 없으면 댓글로는 분석하지 않는다. 아래의 "분석"
  github:
    token: <token>            # 이슈를 읽고, clone과 push를 하고, PR을 여는 데 쓴다.
  workspace:
    root: /data/ade           # 대상 저장소의 clone과 작업 공간을 두는 폴더. 기본은 홈 폴더의 .ade다.
```

- 시간을 넘기면 멈추라는 신호를 먼저 보내 그때까지의 사용량을 받고, 듣지 않으면 container를 지운다. 시도는 `TIMED_OUT`이다. 작업은 `FAILED`로 끝나고 자동으로 다시 하지 않는다. 사람이 [다시 맡길 수 있다](#api). `budgetUsd`를 넘겨 멈춘 것도 같다.
- 계정의 사용 한도에 걸리면 시도는 `LIMIT_EXCEEDED`로 끝나고 작업은 `QUEUED`로 돌아간다. 다시 맡기지 않아도 다른 자원으로 가거나 [초기화를 기다려](#자원) 새 시도로 처음부터 실행한다. 하다 만 파일은 쓰지 않는다. 기다리지 않으려면 취소한다.

- 이슈를 읽거나, 저장소를 받거나, push하다 GitHub에 닿지 않거나 호출 한도에 걸리면 작업을 실패로 끝내지 않고 기다렸다가 다시 한다. 그동안 작업은 `RUNNING`이고 취소할 수 있다. push를 시작한 뒤에는 취소를 받지 않는다. `outage-limit`이 넘으면 `FAILED`로 끝낸다. 권한이 없거나 저장소가 없는 것처럼 기다려도 같은 실패는 바로 끝낸다.

agent를 실행하기 전에 서버가 두 가지를 준비한다.

- **작업 공간**: 서버가 대상 저장소를 `<root>/repos`에 한 번 clone해 두고, 작업마다 기준 branch의 최신 commit에서 `<root>/tasks/<작업 id>`에 worktree를 만든다. branch는 `ade/task-<작업 id>`다. push했거나, 바꿀 것이 없었거나, agent가 끝까지 실행되지 않았으면(오류, 상한, 취소, 준비하지 못함) 지운다. 앞의 시도에서 이어 고치던 것도 그렇다. 검증을 통과하지 못했거나, agent가 끝난 뒤에 취소했거나, push하지 못했으면 남겨 둔다. agent가 고친 파일이 거기에만 있기 때문이다. 지우기 전에 서버가 멈췄으면 다시 켤 때 지운다. 필요 없으면 폴더를 지운다.
- **prompt**: 이슈의 제목, 본문, 댓글과 본문이 가리키는 같은 저장소의 이슈를 넣는다. 공개 저장소에는 누구나 글을 쓸 수 있으므로 저장소의 소유자, 조직 구성원, 협업자가 쓴 글만 넣는다. 그 밖의 사람이 쓴 이슈를 맡기면 실패로 끝난다.

GitHub token은 대상 저장소만 고른 fine-grained token으로 만들고, 권한은 Actions 읽기, Issues와 Contents와 Pull requests 쓰기만 준다. Workflows 권한은 주지 않는다. 그러면 `.github/workflows`를 고친 작업은 push에서 거절되어 `FAILED`가 된다. 다시 맡기면 agent를 새로 실행한다. 서버의 git은 이 token만 쓰고, 이 컴퓨터에 저장된 다른 로그인, SSH로 바꾸는 주소 설정, hook은 쓰지 않는다. agent에는 넘기지 않는다.

agent가 끝나고 [검증](#검증)을 통과하면 서버가 PR을 연다.

- 바뀐 파일을 commit 하나로 만들어 작업의 branch에 push하고(`PUSHED`), `base-branch`로 PR을 연다(`PR_OPENED`). 바뀐 파일이 없으면 `NO_CHANGES`다. 정말 그런지는 [바꿀 것이 없었으면](#바꿀-것이-없었으면)에 적은 대로 확인한다.
- PR 본문에는 이슈 번호, 통과한 검증, 모델과 token, agent의 마지막 응답이 들어간다. PR을 병합해도 이슈는 닫히지 않는다. 작업이 이슈의 일부만 처리했을 수 있어서다. agent의 응답에 있는 `Fixes #12` 같은 표현은 `#12`만 남긴다.
- 바뀐 파일에 등록한 자원의 token이나 key가 그대로 들어 있으면 push하지 않고 `FAILED`로 끝낸다. 다른 모양으로 바꿔 적은 것은 찾지 못한다. 바뀐 내용이 100MB를 넘어도 살필 수 없어 push하지 않는다.
- GitHub에 닿지 않아 PR을 열지 못했으면 `PUSHED`로 두고, 서버를 시작할 때와 1분마다 다시 한다. 작업의 branch로 연 PR이 이미 있으면 새로 열지 않고 그 주소를 쓴다. GitHub가 거절하면(예: `base-branch`가 없어졌다) `FAILED`로 끝내고 이유를 남긴다. 저장소의 이름이 바뀌거나 없어졌으면 계속 `PUSHED`로 남으므로 table `task`에서 직접 `FAILED`로 바꾼다.
- PR을 연 뒤에는 1분마다(`ade.worker.pull-request-interval`) GitHub에서 읽어 병합됐는지, 닫혔는지, 사람이 commit을 몇 개 더했는지, CI가 통과했는지, 기준 branch와 충돌하는지 적는다. CI가 실패했거나 사람이 댓글로 시켰으면 [고친다](#pr을-연-뒤에-고치기). `GET /tasks/<id>`의 `pullRequest`와 지표 `ade_pull_requests_seconds`에서 본다. 한 번에 20개까지, 본 지 오래된 것부터 본다. 병합됐거나 닫힌 PR은 더 읽지 않는다. 닫았다가 다시 연 PR도 따라가지 않는다. 다만 그 PR의 병합을 기다리는 작업([`after`](#api))이 있으면 닫힌 뒤에도 읽어, 다시 열어 병합한 것을 알아챈다. 저장소의 이름이 바뀌거나 없어졌으면 `OPEN`으로 남아 1분마다 읽지 못했다는 로그가 나온다. 그만 읽게 하려면 table `pull_request`에서 `state`를 `CLOSED`로, `ended_at`을 지금으로 바꾼다.
- 병합한 뒤에는 누가 병합했든 그 commit이 기준 branch에서 돈 CI를 본다. **작업**과 프로젝트의 PR 목록에 "기준 CI 진행 중", "통과", "실패"로 나온다. 30분 안에 시작하지 않거나, 취소됐거나, 하루가 지나도 끝나지 않으면 "알 수 없음"이고 통과로 세지 않는다. 실패했으면 일주일 동안 10분마다 다시 보고, 실패했던 workflow가 그 branch에서 모두 다시 통과하면 "복구됨"으로 바꾼다. 다른 branch로 돌려 병합한 PR도 "알 수 없음"이다. 사람이 병합한 것은 적기만 한다. 자동 병합을 멈추거나 되돌리는 PR을 열지 않는다. 이 기능을 넣기 전에 사람이 병합한 PR은 확인하지 않은 것이라 아무 표시도 없다.
- Git LFS로 관리하는 파일은 지원하지 않는다. 서버의 git은 hook을 실행하지 않아 LFS의 파일을 올리지 못한다.

### 바꿀 것이 없었으면

agent가 파일을 하나도 고치지 않고 끝나면 `NO_CHANGES`다. 바꿀 것이 없다는 말만 믿고 다음 일을 시작하지 않는다. agent는 마지막 응답에 왜 그런지와 근거(`경로:줄`)를 정한 모양으로 적고, 서버는 근거가 시작한 commit에 정말 있는지 본 뒤 거기에 맞는 [검증](#검증)을 돌린다. 결과는 작업의 `noChange`에 있다.

| `noChange.result` | 뜻 | 기다리던 작업 |
| --- | --- | --- |
| `CONFIRMED` | 근거로 든 파일이 있고, 거기에 맞는 검증이 통과했다. 저장소에 없는 근거는 빼고 적는다 | 시작한다 |
| `UNCHECKED` | 근거로 든 것은 모두 있지만 맞는 검증 명령이 설정에 없다. 있어도 `test -f`처럼 파일이 있는지만 보는 것이면 같다 | 시작한다 |
| `EXPLAINED` | 묻거나 조사하는 이슈라 글로 답했다 | 사람이 볼 때까지 기다린다 |
| `UNCONFIRMED` | 확인하지 못했다. 정한 모양으로 적지 않았거나, 서로 다르게 여럿 적었거나, 근거가 저장소에 없거나, 없는 것이 섞였는데 코드를 실행해 통과한 검증도 없거나, 검증이 실패했거나, agent도 확실하지 않다고 했다 | 사람이 볼 때까지 기다린다 |
| `ACCEPTED` | 앞의 둘 가운데 하나를 사람이 끝난 것으로 했다. 누가 언제 했는지 남는다 | 시작한다 |

- 인용(`>`)이나 다른 code block 안에 있는 것은 agent의 답으로 읽지 않는다. 남의 글을 옮겼거나 예로 든 것이다.
- 통과했다는 것은 그 파일의 검증이 통과했다는 뜻이다. 그 검증이 이슈가 시킨 것을 정말 확인하는지는 서버가 알지 못한다.
- `EXPLAINED`나 `UNCONFIRMED`면 작업의 화면에서 이유를 보고 **완료로 처리**를 누르거나, 이슈에 `/ade`로 시작하는 댓글을 써 다시 맡긴다. 다시 맡기면 기다리던 작업들이 새 작업을 기다린다. `scope`를 정해 맡긴 작업은 댓글로 다시 맡겨도 이어지지 않는다.
- 검증이 실패해도 작업은 `FAILED`가 되지 않고, agent를 다시 실행하지도 않는다. 검증을 실행하지 못했으면(예: Docker에 닿지 않는다) 전처럼 `FAILED`이고, `retry`하면 검증부터 한다.
- 이 규칙이 생기기 전에 끝난 작업은 `noChange`가 `null`이고, 전처럼 끝난 것으로 본다.
- [PR을 고치는 일](#pr을-연-뒤에-고치기)에는 묻지 않는다. 고칠 것이 없었으면 PR이 그대로 남는다.

### 지시 하나로 끝까지 맡기기

등록한 프로젝트에 하고 싶은 것을 한 번 적으면, 서버가 GitHub 이슈로 나누고 순서를 정해 차례로 맡기고, PR을 열고 병합한다. 나눈 것이 모두 멈추면 병합된 코드를 다시 보고, 남은 일이 있으면 또 나눈다. 지시를 다 채웠다고 볼 때까지 되풀이하고, 사람이 정해야 할 것이 나오면 묻는다. GitHub App으로 연결한 프로젝트(`ade.mode=app`)에만 있다.

프로젝트를 열면 맨 위에 **무엇을 만들까요?** 칸이 있다. 적고 **시작**을 누르면 그 지시의 화면(목표)으로 간다. 고를 것은 더 없다. 누르기 전에 이슈가 공개되는지, PR을 스스로 병합하는지, 얼마까지 쓰는지가 버튼 옆에 보인다.

목표 화면에는 나눈 이슈와 그 순서, 단계, PR, 몇 번째로 나눈 것인지(2차 / 최대 5차), 쓴 비용이 보인다. 실행 중인 이슈와 이슈를 나누는 일에는 에이전트가 마지막으로 한 일도 보인다. 물은 것이 있으면 맨 위에서 답한다. 나아가지 못하면 그 이유가 있고, 끝나면 스스로 병합한 수와 사람이 끼어든 수를 센다. **중지**를 열고 **목표 중지**를 누르면 멈춘다. 생각이 바뀌었으면 [지시를 바꾼다](#도중에-지시를-바꾸기). 프로젝트의 첫 화면과 **프로젝트** 목록의 카드에도 하고 있는 목표가 보인다.

API로도 할 수 있다.

```
curl -X POST localhost:8080/api/v1/projects/<id>/goals \
  -b 'ADE_SESSION=<로그인한 session>' -H '<CSRF header>: <token>' \
  -H 'Idempotency-Key: <요청마다 새로 정한 값>' -H 'Content-Type: application/json' \
  -d '{"instruction":"회원이 비밀번호를 잊었을 때 메일로 다시 정하게 한다. 링크는 30분 뒤에 만료된다."}'
```

CSRF header는 [로그인](#로그인)에 적은 대로 얻는다. 지시는 4000자까지다. 무엇이 되면 끝인지 적을수록 잘 나눈다.

에이전트나 상한을 고르지 않아도 된다. 나누는 것은 읽기만 하는 `goal-planner`가 하고, 서버가 스스로 등록한다. 코드는 프로젝트의 에이전트가 쓴다. 자동 병합을 한 번도 정하지 않은 프로젝트면 **이 지시로 연 PR만** 병합하도록 켠다. 사람이 저장했거나 끈 프로젝트의 규칙은 바꾸지 않는다. 무엇을 병합하고 무엇을 사람에게 넘기는지는 [스스로 병합하기](#스스로-병합하기)와 같다.

끝난 것으로 치는 조건은 둘이다. 처음에 지시를 풀어 적은 요구 사항마다 기준 branch의 코드에서 근거를 찾아야 하고, 그 commit의 CI가 통과해야 한다. 기준 branch에 CI가 없는 저장소면 10분을 기다려 보고 앞의 것만으로 끝낸다. 요구 사항을 채웠다는 것은 agent의 판단이라 틀릴 수 있다. 요구 사항과 근거는 화면의 "완료 조건"과 API의 `requirements`에 있다.

```yaml
ade:
  goal:
    max-rounds: 5     # 코드를 보고 남은 일을 나누는 횟수. 기본값이다.
    max-issues: 20    # 만드는 이슈의 수. 한 번에 8개까지 나눈다. 기본값이다.
    budget-usd: 30    # 추정 비용. 나누고, 고치고, 리뷰한 것을 모두 더한다. 기본값이다.
```

세 값은 지시 하나의 상한이다. 닿으면 새로 실행하지 않고 더 할지 묻는다. 더 하라고 답하면 같은 만큼 는다. 서버가 강제로 꺼져 얼마를 썼는지 모르는 시도는 쓸 수 있던 금액을 다 쓴 것으로 센다.

이럴 때 사람에게 묻는다. 묻는 동안 이미 맡긴 작업은 계속한다. 상한에 닿았을 때만 새로 시작하지 않는다.

| 묻는 때 | 답하지 않아도 이어 가는 때 |
| --- | --- |
| 방향을 정해야 한다. 지시만으로는 알 수 없는 것을 나누는 agent가 묻는다 | 없다 |
| 사람이 볼 것만 남았다. 자동 병합이 넘긴 PR, 닫힌 PR, 멈춘 작업이다 | PR을 병합했다 |
| 두 바퀴를 잇달아 병합한 것 없이 끝냈다 | 없다 |
| 요구 사항은 채웠다고 보았지만 기준 branch의 CI가 통과하지 않았다 | CI를 다시 돌려 통과했다 |
| GitHub가 이슈를 만들지 못하게 하거나, 일을 맡을 에이전트가 없다 | 에이전트를 등록했다 |
| 횟수, 이슈의 수, 비용의 상한에 닿았다. 기준 branch의 설정이 바뀌었다. 나누는 작업을 취소했다. 백업에서 되살렸다 | 기준 branch를 되돌렸다 |

- 질문은 이 지시의 GitHub 이슈에 댓글로 달리고 목표 화면과 API의 `questions`에도 있다. [질문에 답하기](#질문에-답하기)와 같은 방법으로 답한다. "여기서 멈춘다"를 고르거나 "그만"처럼 답하면 멈춘다. 그 밖의 말은 계속하라는 뜻이고, 다음에 나누는 agent가 읽는다.
- 끝나면 같은 이슈에 결과를 댓글로 적고 이름을 부른다(`@이름`). 병합한 PR과 병합하지 않은 PR, 걸린 시간, 예상 비용, 요구 사항, 확인하지 못한 것이 있다. "끝난 것으로 한다"고 답해 끝난 것도 알린다. 사람이 멈춘 것은 알리지 않는다. GitHub에 하루 동안 달지 못하면 그만두므로, 그때는 목표 화면에서 본다.
- 나눈 이슈가 [바꿀 것이 없다고 끝났는데 확인하지 못했으면](#바꿀-것이-없었으면) 이루지 못한 것으로 본다. 그 이유를 다음에 나누는 agent에게 알려 다시 나누게 하고, GitHub의 이슈는 완료가 아니라 "not planned"로 닫는다. 이것만으로 사람에게 묻지는 않는다.
- 멈추려면 화면에서 **목표 중지**를 누르거나, 이 지시의 GitHub 이슈에 `/ade 중지`("멈춰 줘", "그만"도 된다)라고 쓰거나, `POST /api/v1/projects/<id>/goals/<goal id>/cancel`을 부른다. 기다리거나 실행 중인 작업을 취소하고 이슈를 닫는다. 이미 병합한 것은 되돌리지 않고, 열린 PR과 그 이슈는 그대로 둔다.
- 서버를 껐다 켜도 이어 간다. 이슈를 만들라고 한 뒤 답을 받지 못했으면 2분을 기다려 GitHub에서 찾아 보고, 없을 때만 다시 만든다. 그래서 같은 이슈가 둘 생기지 않는다.
- 서버가 만든 이슈의 본문은 저장소를 볼 수 있는 사람이 모두 본다. 공개 저장소면 지시도 공개된다. 비밀번호나 서버의 주소를 적지 않는다.
- 이 지시의 GitHub 이슈에 쓴 `/ade`는 작업이 되지 않는다. 물은 것이 있으면 답이고, 없으면 바꾼 지시다. 나눈 이슈에는 작업을 맡길 수 있고, 그 작업도 이 지시의 것으로 센다.

#### 도중에 지시를 바꾸기

목표가 끝나기 전에는 언제든 바꾸거나 더할 수 있다. 목표 화면의 **지시 바꾸기**에 적거나, 이 지시의 GitHub 이슈에 댓글로 쓴다. 휴대폰의 GitHub 앱에서도 된다.

```
/ade 실패한 이유를 기록하는 것은 뺀다. 대신 다시 시도하는 버튼을 넣는다
```

- 받으면 바로 멈춘다. 새로 실행하거나 병합하지 않고, 나누는 agent가 지금의 코드와 하던 일을 바뀐 지시에 견주어 이어 갈 이슈와 그만둘 이슈를 정한다. 이미 실행 중인 작업은 정할 때까지 그대로 둔다.
- 그만두는 이슈는 작업을 취소하고, PR에 이유를 적고 닫는다. branch는 지우지 않으므로 PR을 다시 열 수 있다. 다시 연 PR은 ADE가 병합하지 않는다. App의 권한이 없어 PR을 닫지 못하면 목표가 멈춰 있고, GitHub에서 직접 닫으면 이어 간다. 이어 가는 이슈의 작업과 PR은 그대로다.
- 이미 병합한 것은 스스로 되돌리지 않는다. 바뀐 지시와 어긋나면 고치는 이슈를 새로 나눈다.
- 앞의 지시와 다르면 새로 적은 것을 따른다. 요구 사항도 다시 적는다. 이 회차는 `max-rounds`에 세지 않는다. 비용과 이슈의 수는 센다.
- 앞에서 물어 둔 질문은 거둔다. 물은 것이 열려 있을 때 GitHub 이슈에 쓴 `/ade`는 그 질문의 답이므로, 지시를 바꾸려면 화면에서 하거나 먼저 답한다.
- 바꾼 지시도 GitHub 이슈의 댓글로 남아(이슈를 만들기 전에 바꾼 것은 화면에만 있다) 저장소를 볼 수 있는 사람이 모두 본다. 한 목표에 20번까지다. 넘으면 409(`ADE-093`)다.
- 그 저장소에 일을 맡길 수 있는 사람의 댓글만 받는다.

### 이슈에 댓글로 맡기기

등록한 저장소의 이슈에 `/ade`로 시작하는 댓글을 쓰면 API를 부르지 않고 맡길 수 있다.

```
/ade 로그인 화면만 고치고, API는 건드리지 않는다
```

- 뒤에 적은 말이 `instruction`이 된다. `/ade`만 써도 된다. 이슈 전체를 그 저장소의 기본 에이전트(`default-agent`)가 맡는다. 범위나 에이전트를 고르려면 [API](#api)로 맡긴다. 순서는 [댓글로 적는다](#댓글로-순서-정하기).
- 저장소의 소유자, 조직 구성원, 협업자의 댓글만 본다. 이슈도 그런 사람이 쓴 것이어야 한다.
- 맡았다는 것과 어떻게 끝났는지(PR의 주소, 실패한 이유 등)를 이슈에 댓글로 단다. API로 맡긴 작업에는 달지 않는다. 실패한 이유에는 검증 출력의 끝부분이 들어갈 수 있다.
- 이 이슈를 다른 지시로 맡은 작업이 진행 중이면 맡지 않고 그렇게 답한다. 이 이슈로 연 PR을 서버가 고치는 중일 때도 같다. 연 PR을 고치려면 그 PR에 댓글을 쓴다.
- 이 이슈에 열린 PR이나 끝나지 않은 작업, 하고 있는 분석, 정하지 않은 제안이 있으면 맡지 않고 무엇이 있는지 답한다. 답하기 전에 PR을 GitHub에서 다시 읽으므로, 병합하거나 닫고 바로 써도 된다. 남은 제안은 화면에서 모두 맡기거나 버리면 더 막지 않는다. PR이 하나 더 열려 서로 충돌하는 일을 막는다. 그래도 따로 맡기려면 첫 줄에 `/ade 별도 작업`만 쓰고 지시는 다음 줄부터 적는다. 이미 병합한 PR은 막지 않는다. `/ade #12 뒤에`로 그 작업을 기다리게 한 것도 막지 않는다.
- 댓글 하나는 한 번만 한다. 이미 맡은 댓글을 고쳐 써도 다시 하지 않는다.
- 1분마다(`ade.worker.pull-request-interval`) 읽는다. 서버가 저장소를 처음 본 때부터 쓴 댓글만 본다. 그 뒤로 서버가 꺼져 있던 사이의 댓글은 켠 뒤에 본다.
- 첫 줄에 `/ade 분석`만 쓰면 작업이 아니라 [분석](#댓글로-분석하기)을 한다.
- 이슈에 답을 기다리는 [질문](#질문에-답하기)이 있으면 `/ade Q12 2`처럼 답한다. 답이 아닌 `/ade`는 맡지 않고 답하는 법을 알린다. `/ade 분석`과 `/ade 별도 작업`, 순서를 적은 것은 그대로 한다.
- 답하려면 token에 Issues 쓰기 권한이 있어야 한다. 읽기만 있으면 작업은 하고 답은 달지 못한다.

#### 댓글로 순서 정하기

같은 곳을 고칠 작업들은 차례로 해야 [충돌](#pr이-충돌하면)하지 않는다. 앞의 이슈에 먼저 `/ade`를 쓰고, 다음 이슈에 이렇게 쓴다.

```
/ade #12 뒤에 로그인 화면만 고친다
```

여럿을 기다리려면 `/ade #12, #13 뒤에`처럼 나눠 적는다. 모두 끝나야 시작한다. `#12, 13 뒤에`, `#12와 #13 뒤에`, `#12/#13 뒤에`, `#12 뒤에, #13 뒤에`도 같다. 50개까지 적는다.

- #12의 작업이 연 PR이 병합된 뒤에, 그때의 기준 branch에서 시작한다. 바꿀 것이 없어 끝났으면, 정말 그런지 [확인했을 때만](#바꿀-것이-없었으면) 시작한다. 지시는 없어도 되고, 다음 줄부터 적어도 된다.
- 번호는 이슈의 것이나 ADE가 연 PR의 것이다. 이슈 하나에 끝나지 않은 작업이 여럿이면 맡지 않고, PR의 번호로 적으라고 답한다. 아직 아무 작업도 맡지 않은 번호가 하나라도 있으면 맡지 않고 어느 번호인지 답한다.
- 맡았다는 답에 무엇을 기다리는지 적는다. `#12 뒤에`로 시작하는 말은 순서로 읽는다. 지시면 `지시: #12 뒤에 줄을 넣는다`처럼 앞에 다른 말을 둔다.
- `#12가 끝나면`이나 `이슈 #12 뒤에`처럼 순서를 적은 것 같은데 위의 모양이 아니거나, `#12 뒤에 있는 버튼을 지운다`처럼 순서인지 지시인지 알 수 없으면, 바로 시작하지 않고 쓰는 법을 답한다. `#12 화면 뒤에 버튼을 넣는다`처럼 번호와 `뒤에` 사이에 다른 말이 있으면 지시로 읽고 바로 시작한다.
- 앞의 작업이 실패하거나 취소되거나 PR이 닫히면 뒤의 작업은 계속 기다린다. 앞의 이슈에 `/ade`를 새로 쓰면, 기다리던 작업들이 새로 맡은 작업을 기다린다. 화면이나 API로 옛 작업을 다시 맡겨도 이어진다. PR이 닫혔다고 ADE가 스스로 다른 작업에 잇지는 않는다. 나란히 맡긴 작업이 같은 일인지 알 수 없고, PR을 다시 열어 병합할 수도 있다. 할 일에 "뒤 작업 막힘"으로 보인다. 함께 기다리던 다른 작업은 그대로 기다린다.
- 이미 맡은 작업의 순서를 댓글로 바꾸지는 못한다. 화면에서 취소하고 다시 맡긴다. PR의 댓글과 `/ade 분석`에는 순서를 적지 않는다.

### PR을 연 뒤에 고치기

PR의 CI가 실패하거나 사람이 PR에 댓글로 시키면, 같은 작업이 같은 PR에서 고친다.

- 작업이 `QUEUED`로 돌아가 처음 맡길 때와 같은 에이전트로 다시 실행한다. 자원을 기다리는 것, 검증, 취소, 서버가 멈춘 뒤의 복구도 같다. token도 한 번 더 쓴다.
- agent는 기준 branch가 아니라 PR의 마지막 commit에서 시작한다. 사람이 더한 commit도 들어 있다. [충돌한 PR](#pr이-충돌하면)만 다르다.
- 고친 것은 commit 하나로 더한다. PR의 마지막 commit이 그대로일 때만 push하므로 그사이 사람이 더한 commit을 덮어쓰지 않는다.

**CI 실패.** 사람이 맡기지 않아도 고친다. GitHub Actions만 본다.

```yaml
ade:
  worker:
    max-fixes: 2          # PR 하나에서 CI 실패를 스스로 고치는 횟수. 기본값이다. 0이면 고치지 않는다. PR을 열기 전의 검증과 목표의 PR의 충돌도 이 횟수만큼 따로 고친다.
    max-questions: 3      # agent가 맡은 일 하나에서 사람에게 물을 수 있는 수. 기본값이다. 0이면 묻지 않는다.
    task-budget-usd: 5    # 작업 하나에 쓰는 추정 비용의 상한(달러). 기본값이다.
```

- PR의 마지막 commit에서 돈 실행이 모두 끝났고 실패하거나 시간을 넘긴 것이 있을 때 시작한다. 취소됐거나 승인을 기다리는 실행만 있으면 코드의 문제가 아니라 건드리지 않는다. 앞의 commit에서 늦게 끝난 실패도 보지 않는다.
- 실패한 job(5개까지)의 로그에서 실패한 테스트의 이름과 끝부분을 agent에 넘긴다. 로그가 하나도 없으면(예: CI를 돌리던 컴퓨터가 도중에 멈췄다) 시작하지 않고 10분마다 다시 본다. 그래도 시키려면 댓글로 시킨다.
- 같은 commit의 실패는 한 번만 고친다. 사람이 CI를 다시 돌려 또 실패해도 마찬가지다. `max-fixes`번 고쳐도 실패하면 사람을 기다린다. 댓글로 시키면 그 뒤부터 다시 센다.
- 고치는 데 쓰는 돈은 처음 맡긴 일과 합쳐 [작업 하나의 상한](#작업-하나에-쓰는-돈)까지다.

**댓글.** `/ade`로 시작하는 글을 쓰면 그 일을 한다. PR의 댓글, review를 제출하며 쓰는 글, 줄에 다는 댓글 모두 된다.

```
/ade 이름을 줄이고, 테스트를 하나 더해 줘
```

- 줄마다 댓글을 달고 review를 `/ade 반영해 줘`로 제출하면 줄에 단 댓글까지 한 번에 한다. 지난번에 시킨 뒤로 쓴 글과, 배경으로 그 전의 대화를 agent에 넘긴다. CI가 실패한 채면 그 로그도 넘긴다. `/ade`만 적었는데 새로 쓴 글도, 실패한 CI도, 충돌도 없으면 시작하지 않는다.
- 저장소의 소유자, 조직 구성원, 협업자의 글만 본다. 공개 저장소에는 누구나 글을 쓸 수 있다.
- 물어보아도 된다. 고칠 것이 없으면 답만 단다.
- 고치다가 PR에 [질문](#질문에-답하기)을 달고 멈췄으면 `/ade Q12 2`처럼 답한다. 답은 새로 시킨 것으로 보지 않는다. 답이 아닌 것을 시키면 답하는 법을 알리고, 시킨 것은 그 일이 끝난 뒤에 한다.
- 같은 댓글은 한 번만 한다. 이미 넘긴 댓글을 고쳐 써도 다시 하지 않으므로 새로 쓴다. 실행하는 사이에 시킨 것은 끝난 뒤에 모아서 한다.
- `FAILED`나 `CANCELED`로 끝난 작업도 PR이 열려 있으면 새로 시켜 다시 시작할 수 있다.

<a id="pr이-충돌하면"></a>
**충돌.** 다른 PR이 먼저 병합되어 충돌하면 화면의 PR 옆에 "충돌"이 보인다. [지시 하나로 시작한 목표](#지시-하나로-끝까지-맡기기)의 PR이면 서버가 `max-fixes`번까지 스스로 푼다. 목표를 멈췄거나 상한에 닿았으면 풀지 않는다. 그런 PR과 다른 PR은 `/ade`라고 쓰면 agent가 푼다. 다른 일을 시켜도 충돌을 함께 푼다. 첫 화면과 할 일, 작업 하나에서 여는 충돌 비교 화면(`/ui/tasks/<작업 id>/conflict`)에서 양쪽이 무엇을 바꿨는지, 어느 쪽을 고르면 무엇이 사라지는지 먼저 볼 수 있다. 여는 것만으로는 agent를 실행하거나 GitHub에 쓰지 않는다.

- 서버가 PR의 마지막 commit과 기준 branch의 최신 commit을 합쳐, 충돌한 곳을 표시한 채로 agent에 넘긴다. 결과는 둘을 부모로 하는 merge commit 하나로 더한다. 앞의 commit을 고쳐 쓰지 않는다.
- 검증은 합친 결과에서 돌린다. 폴더는 PR이 새 기준 branch와 다른 파일로 고른다.
- 충돌한 곳의 표시가 남으면 push하지 않고, 검증이 실패했을 때처럼 이어서 고친다.
- 물어보기만 했으면 답만 달고 충돌은 그대로 둔다. 한쪽이 지운 파일처럼 표시가 없는 충돌에서 agent가 파일을 하나도 바꾸지 않았을 때도 그렇다. 이때는 사람이 합친다. submodule이 충돌해도 사람이 합친다.
- CI 실패를 고칠 때는 합치지 않는다. 충돌한 PR에서는 GitHub가 `pull_request`로 시작하는 CI를 돌리지 않는다. 화면의 CI는 충돌하기 전의 것일 수 있다.

끝나면 어떻게 했는지 PR에 댓글로 단다. CI 실패를 고친 것은 commit만 더하고, 고치지 않았거나 고치지 못했을 때만 댓글을 단다. 댓글로 시킨 것은 취소했을 때도 단다. 고치지 못한 이유에는 검증 출력의 끝부분이 들어갈 수 있다. GitHub에 닿지 않으면 하루 동안 1분마다 다시 한다. worker를 끈 서버(`ade.worker.enabled: false`)는 댓글을 보내지 않는다.

`GET /tasks/<id>`의 `fixes`에 무엇 때문에(`kind`가 `CI`나 `REVIEW`), 어느 commit에서 시작해 고쳤는지와 결과가 있다. 그 일을 한 시도는 `attempts`의 `fixNumber`가 같다. 처음 맡긴 일은 0이다.

| `result` | 뜻 |
| --- | --- |
| `PUSHED` | 고친 commit을 더했다. |
| `NO_CHANGES` | agent가 고칠 것이 없다고 보았다. 이유는 PR의 댓글과 그 시도의 `finalResponse`에 있다. |
| `DROPPED` | 그사이 PR이 끝났거나 사람이 commit을 더해 그만두었다. 댓글로 시킨 것은 새 commit에서 다시 하고, CI 실패는 새 commit에서 또 실패하면 고친다. CI 실패는 이것도 횟수에 센다. |
| `null` | 고치는 중이거나, 작업이 `FAILED`나 `CANCELED`로 끝났다. |

고친 것이 [검증](#검증)을 통과하지 못하면 처음 맡겼을 때처럼 이어서 고친다. 횟수는 처음 맡긴 일과 합쳐 센다. 끝내 통과하지 못한 것과 agent의 오류, 시간과 금액의 상한은 `FAILED`다. PR은 열린 채로 있고, `retry`하면 그 일을 다시 한다.

### 스스로 병합하기

규칙에 맞는 PR을 사람을 거치지 않고 병합한다. 저장소마다 켜고, 기본은 꺼져 있다. GitHub App으로 연결한 프로젝트(`ade.mode=app`)에만 있다. 프로젝트의 **자동 병합** 화면에서 "켜기"만 누르면 된다. 리뷰할 에이전트를 고르지 않았으면 코드를 쓰는 에이전트와 모델, 자원, 상한이 같고 읽기만 하는 `merge-reviewer`를 만들어 맡긴다.

CI를 통과한 PR을 1분마다 보며 아래를 차례로 한다. 하나라도 어긋나면 병합하지 않고 사람에게 넘긴다. 이유는 PR의 댓글과 화면에 있다.

1. 바뀐 파일을 규칙과 견준다. AI에 묻지 않는다.
2. 기준 branch가 앞서 나갔으면 PR에 합치고 CI를 다시 기다린다. 따로 통과한 PR 둘이 합쳐져 깨지는 것을 막는다.
3. PR의 마지막 commit에서 바뀐 파일에 맞는 [검증](#검증)을 서버가 새로 실행한다. 실패하면 AI에 묻지 않고 넘긴다.
4. 코드를 쓰지 않은 에이전트가 그 commit을 새로 읽고, 검증의 결과와 출력을 함께 보고 리뷰한다. 이 에이전트는 읽기만 하고 테스트를 직접 실행하지 않는다. PR의 코드가 리뷰를 바꾸지 못하게 하려는 것이다. 코드를 쓴 agent가 한 말은 넘기지 않는다. 걱정되는 것이 하나라도 있거나 답의 모양이 다르면 넘긴 것으로 본다.
5. 리뷰한 그 commit일 때만 병합한다. 이 작업을 기다리던(`after`) 작업이 이어서 시작한다. 다른 작업도 함께 기다리면 그것까지 끝나야 시작한다.
6. 병합한 commit의 CI를 본다. 실패하면 이 프로젝트의 자동 병합을 멈추고, 그 병합만 되돌리는 PR을 연다.

| 사람에게 넘기는 것 | 기본값 |
| --- | --- |
| 큰 PR | 파일 10개나 300줄을 넘는다. 고칠 수 있다 |
| 위험한 파일을 바꿨다 | DB의 migration과 SQL, 로그인과 권한, 결제와 정산, build와 의존성, Docker와 배포, 서버의 설정. 파일의 이름으로 가린다. 고칠 수 있다 |
| CI와 agent의 규칙을 바꿨다 | `.github`, `AGENTS.md`, `CLAUDE.md`(와 `AGENTS.override.md`, `CLAUDE.local.md`), `.claude`, `.codex`, `.mcp.json`, `CODEOWNERS`, `.gitattributes`, `.gitmodules`. 설정으로 뺄 수 없다 |
| 테스트 파일을 지웠거나 옮겼다. 이미지나 jar처럼 바뀐 내용을 글로 볼 수 없다 | 늘 |
| 사람이 commit을 더했거나 기준 branch를 합쳤거나 의견을 남겼다. 초안이거나 충돌한다 | 늘. 목표의 PR은 충돌을 [스스로 풀어 보고](#pr이-충돌하면) 풀지 못한 것만 넘긴다. `/ade`로 시켜 다 한 의견은 끝난 것으로 본다 |
| 병합할 commit이 서버의 검증을 통과하지 못했거나 검증을 실행하지 못했다 | 늘 |
| CI가 없거나, 저장소의 보호 규칙이나 다른 검사가 막는다 | 30분을 기다린 뒤 |
| 리뷰할 에이전트가 그 PR의 코드를 썼거나, [작업 하나의 상한](#작업-하나에-쓰는-돈)을 다 썼다 | 늘. 리뷰에 쓴 돈도 작업의 것으로 센다 |

- 넘긴 PR은 사람이 병합한다. commit이나 규칙이 바뀌면 다시 본다. PR에 `/ade`로 시켜 고치면 새 commit을 처음부터 다시 본다.
- 한 프로젝트에서는 PR을 하나씩 병합한다. 기준 branch의 CI가 실패해 있으면 고쳐질 때까지 병합하지 않는다.
- 규칙은 저장하면 이미 열린 PR에도 바로 적용된다. "끄기"를 누르면 그 뒤로는 하나도 병합하지 않는다. 백업에서 되살리면 모든 프로젝트에서 꺼진다.
- 되돌리는 PR은 스스로 병합하지 않는다. CI가 우연히 실패했을 수도 있어 사람이 정한다. 그 뒤에 병합한 것과 충돌하면 PR을 열지 않고 이유를 댓글로 남긴다. 고쳤거나 되돌렸으면 화면에서 다시 켠다. 목표는 되돌린 까닭을 보고 남은 일을 다시 나누거나 묻는다. 멈춘 이유는 다시 켜면 사라진다. 그사이 기준 branch의 CI가 다시 통과했으면 멈추기만 하고 되돌리는 PR은 열지 않는다. 서버의 git이 2.40 이상이어야 한다.
- 병합한 뒤 30분 안에 기준 branch의 CI가 시작하지 않으면 결과를 알 수 없는 것으로 두고 멈추지 않는다. 병합한 뒤의 문제를 알아채려면 기준 branch에 push할 때도 CI가 돌아야 한다. 정해 둔 시각이나 댓글로 도는 workflow는 세지 않는다.
- 같은 화면에 사람을 기다리는 PR, 스스로 병합한 PR과 리뷰한 글, 살펴본 PR 가운데 스스로 병합한 비율과, 그 뒤 CI가 통과하거나 실패하거나 알 수 없는 수가 있다. 사람의 직접 승인 없이 들어간 코드를 나중에 모아 볼 수 있다.
- 리뷰는 PR을 고칠 때와 같은 길로 실행한다. `GET /tasks/<id>`의 `fixes`에 `kind`가 `MERGE_REVIEW`로 있고, `result`는 `APPROVED`나 `HELD`, 리뷰한 글은 `report`다. 진행은 `autoMerge`에 있다. 리뷰를 끝내지 못하면 작업을 실패로 두지 않고 PR을 넘긴다.
- 파일의 이름과 AI의 리뷰로 가리는 것이라 위험한 변경을 모두 알아채지는 못한다. 돈이나 로그인을 다루는 폴더는 규칙에 직접 적는다.

### 서버가 멈추면

서버가 멈췄다 켜지면 실행하던 작업을 이어 간다. 어디까지 했는지는 DB와 작업 공간을 보고 정한다.

| 멈춘 때 | 다시 켜면 |
| --- | --- |
| agent를 실행하는 중 | 그 시도를 `INTERRUPTED`로 끝내고 새 시도로 처음부터 실행한다. 하다 만 파일은 쓰지 않는다. |
| agent가 끝난 뒤, push를 저장하기 전 | agent를 다시 실행하지 않고 검증부터 한다. 작업 공간이 지워졌으면 새 시도로 실행한다. |
| push한 뒤, PR의 주소를 저장하기 전 | PR을 찾고, 없으면 연다. |
| PR을 고친 commit을 push한 뒤, 저장하기 전 | PR의 마지막 commit이 그 commit인지 보고, 맞으면 다시 push하지 않는다. |
| PR에 댓글을 단 뒤, 저장하기 전 | 댓글에 넣은 보이지 않는 표시를 찾고, 없을 때만 단다. |
| 취소를 받고, 멈추기 전 | 이어 가지 않고 `CANCELED`로 끝낸다. |

agent나 분석이 끝난 순간에 DB에 닿지 않으면 `outage-limit`까지 기다렸다가 결과를 저장한다. 다른 오류로 저장하지 못했으면, 1분 안에 그 시도를 `INTERRUPTED`로 끝내고 새 시도로 실행한다. 아래의 횟수에 함께 센다. 검증이나 push의 결과를 저장하지 못했으면 1분 안에 검증부터 다시 한다. 한 시도에서 `max-interruptions`번 되풀이되면 `FAILED`로 끝낸다. 다시 맡기면 검증부터 한다. 그사이 취소를 받았으면 `CANCELED`로 끝낸다.

- agent를 실행하는 중에 서버가 연달아 3번(`max-interruptions`) 멈춘 작업은 `FAILED`로 끝낸다. 그 작업이 서버를 멈추게 한 것일 수 있고, 처음부터 다시 할 때마다 token을 쓴다. 서버를 직접 껐다 켠 것도 센다. 다시 맡길 수 있지만, 그때 또 멈추면 바로 `FAILED`로 끝낸다.
- Ctrl+C나 `SIGTERM`으로 서버를 멈추거나 terminal을 닫으면 하던 일을 바로 끊고 agent의 container를 지운 뒤 끝난다. 작업은 실패로 끝나지 않고, 다시 켜면 위의 표대로 이어 간다. Claude는 끊기 전에 그때까지 쓴 양을 받아 적는다(8초까지 기다린다). 받지 못했거나 Codex면 쓴 양을 알 수 없어, 예산이 있는 자원에서는 예약한 금액을 뺀다.
- 서버를 강제로 끝내면 실행 중이던 agent의 container는 서버를 다시 켤 때까지 남아 token을 쓴다. 에이전트의 `budgetUsd`를 넘지는 않는다.
- 새 버전을 처음 켜면 DB의 schema를 바꾼다. 이때 강제로 끝내면 MySQL이 하다 만 변경을 되돌리지 못해 서버가 다시 뜨지 않을 수 있다. 서버에 설치했으면 [`sudo ade rollback`](docs/running.md#올린-버전을-되돌리기)으로 올리기 전의 버전과 기록으로 돌아가고, 아니면 DB를 사람이 고쳐야 한다.
- DB 하나에 서버는 하나만 띄운다. 둘을 띄우면 나중에 켠 서버가 다른 서버의 실행 중인 작업까지 다시 실행한다.

### 백업에서 되살리면

백업한 뒤의 일은 기록에 없다. 이미 했을 수 있어, 서버는 알 수 없는 일을 다시 하지 않는다. DB의 `restoration`에 되살린 때가 적혀 있을 때만 그렇다. [`sudo ade restore`](docs/running.md#백업과-되살리기)가 적는다. `mysqldump`로 직접 되돌렸으면 서버를 켜기 전에 `insert into restoration (restored_at) values (utc_timestamp(6))`을 실행한다.

- 기다리거나 실행 중이던 작업은 GitHub에서 그 작업의 PR을 찾아 잇는다. 없으면 `FAILED`로 끝낸다. 필요하면 `retry`한다.
- 기다리거나 실행 중이던 분석은 끝낸다.
- 이슈의 댓글로 맡긴 일이면 어떻게 됐는지 이슈에 답한다. 백업한 뒤에 이미 답했으면 답이 둘이 된다.
- CI가 아직 실패한 PR은 두 번까지 다시 고친다. 백업한 뒤에 이미 고쳐 본 것일 수 있다.
- 되살리기 전에 쓴 `/ade` 댓글로는 시작하지 않고, 했는지 알 수 없다고 답한다. 아직이면 새로 쓴다. PR에 시킨 것 가운데 이미 답한 것에는 다시 답하지 않는다.
- 백업한 뒤에 맡긴 작업은 기록에 없다. 그 작업이 연 PR은 GitHub에 그대로 있지만, 서버가 CI나 댓글을 보지 않는다. 사람이 이어서 한다.
- 백업한 뒤에 쓴 token과 금액도 기록에 없다. API key의 `budget-usd`가 그만큼 더 남은 것으로 보인다.
- 백업한 뒤에 분석의 제안을 맡겼으면 화면에는 아직 고르지 않은 것으로 보인다. 다시 맡기면 PR이 하나 더 열린다.

## 에이전트

역할, 실행기, 모델, 도구, 자원, 상한을 묶어 이름을 붙인다. 작업을 맡길 때 이름으로 고른다. 서버를 처음 켠 뒤에 하나 이상 등록한다. [로그인을 켠 서버](#로그인)(`ade.mode=app`)는 `default-agent`의 이름으로 등록한 에이전트가 없으면 켜질 때 스스로 등록하므로 하지 않아도 된다([기본 에이전트](#기본-에이전트)).

```
curl -X PUT localhost:8080/agents/kotlin-backend -H 'Content-Type: application/json' -d '{
  "model": "<모델 이름>",
  "resources": ["claude-main"],
  "role": "Kotlin과 Spring으로 서버를 만드는 개발자다.",
  "allowedTools": ["Read", "Edit", "Write", "Bash(./gradlew *)", "Bash(git status *)", "Bash(git diff *)", "Bash(git log *)", "Bash(git show *)", "Bash(git ls-files *)", "Bash(git blame *)", "Bash(rm *)", "Bash(mv *)"],
  "timeLimitMinutes": 30,
  "budgetUsd": 5
}'
curl -X PUT localhost:8080/agents/issue-analyst -H 'Content-Type: application/json' -d '{
  "executor": "SPRING_AI",
  "model": "claude-opus-5-6",
  "resources": ["anthropic-key"],
  "budgetUsd": 1
}'
curl -X PUT localhost:8080/agents/codex-backend -H 'Content-Type: application/json' -d '{
  "executor": "CODEX_CLI",
  "model": "gpt-6.2-sol",
  "resources": ["openai-key"]
}'
curl -X PUT localhost:8080/agents/claude-then-codex -H 'Content-Type: application/json' -d '{
  "model": "<모델 이름>",
  "resources": ["claude-main"],
  "fallback": "codex-backend"
}'
curl localhost:8080/agents                  # 에이전트마다 마지막 버전
curl localhost:8080/agents/kotlin-backend   # 그 에이전트의 모든 버전. 새 것부터다.
```

- `model`은 반드시 적는다. `resources`는 아래의 [자원](#자원)의 `name`이고, `selection`이 `AUTOMATIC`일 때만 적지 않는다. `role`은 prompt의 맨 앞에 넣고, 없어도 된다. 나머지를 적지 않으면 첫째 예의 값이 기본값이다. `allowedTools`의 기본값에는 [다른 언어](#실행-환경)의 `npm`, `npx`, `node`, `pnpm`, `yarn`, `python`, `python3`, `pip`, `pytest`, `uv`, `go`, `mvn`, `./mvnw`도 있다. 다만 `executor`는 `CLAUDE_CLI`이고, `SPRING_AI`의 `allowedTools`는 아래의 도구 전부다. `timeLimitMinutes`는 1440(하루)까지, `budgetUsd`는 1000까지 소수점 아래 두 자리로 적는다.
- 같은 이름으로 다시 보내면 새 버전이 되고 앞의 버전은 남는다. 적지 않은 값은 앞의 버전에서 가져오지 않는다. 내용이 같으면 버전이 늘지 않는다.
- 작업은 실행을 시작할 때의 마지막 버전으로 실행한다. 어느 버전으로 실행했는지는 시도의 `agent`와 `agentVersion`에 남는다.
- 실행기(`executor`)는 셋이다. 이미 등록한 이름의 실행기는 바꿀 수 없다(409). 맡긴 작업이 이름으로 마지막 버전을 쓰기 때문이다.
  - `CLAUDE_CLI`: 코드를 고치는 작업을 맡는다. 구독 `claude-subscription`과 `anthropic-api-key`를 쓸 수 있다.
  - `CODEX_CLI`: 코드를 고치는 작업을 맡는다. `openai-api-key`만 쓸 수 있다. ChatGPT 구독으로는 실행하지 않는다. 서버가 비용을 계산하므로 모델의 가격이 설정 `ade.model-prices`에 있어야 한다. `allowedTools`에는 [아래의 표기](#codex의-도구)만 적을 수 있다.
  - `SPRING_AI`: 이슈를 읽기만 하는 [분석](#분석)을 맡는다. `anthropic-api-key`만 쓸 수 있다. `allowedTools`는 `list_files`, `read_file`, `search_text`, `read_issue` 가운데서 고른다. `CODEX_CLI`처럼 모델의 가격이 있어야 한다.
  - 도구나 가격이 맞지 않으면 422다.
- 등록하지 않았거나, 실행기가 쓸 수 없거나, 예산이 한 번 실행할 만큼도 안 되는 자원을 적으면 422다.
- `timeLimitMinutes`와 `budgetUsd`는 실행 한 번의 상한이다. 작업 하나는 여러 번 실행할 수 있어 [상한이 하나 더 있다](#작업-하나에-쓰는-돈).
- 에이전트를 설정 파일(`ade.agent`)에 적던 때에 접수한 작업은 기본 에이전트가 맡는다. `default-agent`를 적고 그 이름의 에이전트를 등록할 때까지 `QUEUED`로 기다린다.
- `selection`은 자원을 고르는 방식이다. 적지 않으면 `FIXED`다. 왜 그 자원을 골랐는지는 시도의 `resourceReason`에 남는다.
  - `FIXED`: `resources`에 적은 하나만 쓴다.
  - `ORDERED`: `resources`에 적은 차례대로 보고, 지금 쓸 수 있는 첫 자원을 쓴다.
  - `AUTOMATIC`: `resources`를 적지 않는다. 실행기가 쓸 수 있는 자원 가운데 구독을 API key보다 먼저 쓴다. 그 안에서는 언제 초기화될지 모르는 구독을 먼저 한 번 쓰고, 그다음은 한도의 초기화나 `last-day`가 가까운 것부터 쓴다. 5시간 한도는 쓰던 구독의 것이 늘 가장 가까워 차례를 정할 때 보지 않는다.
- `fallback`에는 다른 에이전트의 이름을 적는다. 자원을 지금 하나도 쓸 수 없으면(한도, 예산, 마지막 날, 자리) 기다리지 않고 그 에이전트가 작업을 처음부터 실행한다. 예를 들어 구독으로 Claude를 쓰다가 한도에 걸리면 Codex가 이어 맡는다. 거기에도 없으면 그 에이전트의 `fallback`을 본다.
  - 작업을 꺼낼 때마다 맡긴 에이전트부터 다시 본다. 한도가 풀리면 원래 에이전트로 돌아온다. 실제로 실행한 에이전트와 이유는 시도의 `agent`, `resourceReason`에 남는다.
  - 구독에 다른 작업이 돌고 있어 자리가 없을 때도 넘어간다. API key에 돈을 쓰기보다 기다리는 것이 나으면 적지 않는다.
  - 먼저 등록한, 작업을 맡는 에이전트만 적을 수 있다. 따라가면 자기에게 돌아오는 연결은 422다.
- 등록한 뒤에 설정에서 자원을 빼면, 그 자원을 쓰는 에이전트의 작업은 `fallback`이 맡고, 없으면 `FAILED`로 끝난다. 설정이나 에이전트를 고치고 다시 맡긴다.
- 코드를 고칠 도구가 하나도 없는 에이전트(예: `Read`와 `Bash(git diff *)`뿐)는 작업을 맡지 못한다. 기본 에이전트나, 코드를 고치는 에이전트의 `fallback`으로도 적을 수 없다. 병합 전 리뷰와 Goal을 나누는 일은 맡는다. 서버가 읽기만 한다고 아는 도구뿐일 때만 막는다. 맡긴 뒤에 도구를 빼면 `fallback`이 맡고, 없으면 까닭을 남기고 `FAILED`로 끝난다.
- `allowedTools`에 없는 명령은 묻지 않고 거절하고 서버의 로그에 남긴다. 직접 적을 때 `Bash(rm *)`, `Bash(mv *)`를 빼면 파일을 지우거나 옮기지 못한다. `git log`처럼 읽기만 하는 git 명령도 적어야 한다. 허용하지 않은 명령이 하나라도 섞이면 `&&`나 `|`로 묶은 것이 모두 거절된다.
- `CLAUDE_CLI`가 실행하는 명령 하나는 10분(`timeLimitMinutes`가 더 짧으면 그 시간)이 지나면 끊는다. agent는 명령마다 `timeLimitMinutes`까지 늘릴 수 있다. 명령의 입력은 닫혀 있어, 입력을 기다리는 명령은 멈추지 않고 바로 끝난다.
- 비용은 가격표로 계산한 추정이다. `CLAUDE_CLI`는 Claude Code가, 나머지는 서버가 `ade.model-prices`로 계산한다. 구독으로 실행하면 실제 청구액이 아니다.

### 기본 에이전트

`ade.mode=app`이면 서버를 켤 때 기본 에이전트가 없는지 보고, 없으면 아래의 내용으로 등록한다. 이름은 `ade.default-agent`와 `ade.default-analyst`이고, 적지 않았으면 `basic`과 `basic-analyst`다. 이미 있는 이름은 고치지 않는다. 바꾸고 싶으면 **에이전트** 화면에서 고친다.

| 맡는 일 | 등록하는 때 | 실행기와 모델 | 상한 |
| --- | --- | --- | --- |
| 작업 | Claude 구독이나 Anthropic의 API key가 있다 | `CLAUDE_CLI`, `claude-sonnet-5-6` | 60분, 5달러 |
| 작업 | OpenAI의 API key만 있다 | `CODEX_CLI`, `gpt-6.2-sol` | 60분, 5달러 |
| 분석 | Anthropic의 API key가 있다 | `SPRING_AI`, `claude-sonnet-5-6` | 15분, 1달러 |

자원은 서버가 고르고(`AUTOMATIC`), 도구는 기본값이고, 역할은 비워 둔다. 자원의 예산이 한 번 실행할 만큼도 안 되면 등록하지 못한다. 그래도 서버는 켜지고, 무엇이 없는지 로그와 화면에 나온다.

### Codex의 도구

Codex에는 도구마다 허용하는 설정이 없다. image에 든 hook([`AllowTools.java`](docker/agent/codex/AllowTools.java))이 도구를 쓰기 전마다 `allowedTools`와 맞춰 보고 막는다.

- `Edit`나 `Write`: 파일을 고치고, 만들고, 지운다. Codex에서는 도구 하나(`apply_patch`)라 나누지 못한다.
- `Read`: 읽기만 하는 명령(`cat`, `rg`, `grep`, `ls`, `sed -n '1,80p'` 등). Codex에는 파일을 읽는 도구가 따로 없다. 없으면 파일을 거의 읽지 못한다.
- `Bash(./gradlew *)`: 그렇게 시작하는 명령. `*`는 끝에만 둔다. 끝에 없으면 똑같은 명령만이다. `Bash`는 모든 명령이다.
- `&&`, `;`, `|`로 이은 명령은 하나씩 모두 허용해야 실행한다. 파일로 보내기(`>`), `$(...)`, 변수, background처럼 hook이 뜻을 분명히 알 수 없는 것은 거절한다. 그런 명령이 필요하면 `Bash`를 적는다.
- Codex는 hook이 실패하면 막지 않고 그대로 실행한다. 서버가 그것을 보면 실행을 멈추고 시도를 `FAILED`로 끝낸다. 이미 실행한 명령은 되돌리지 못한다. 그래서 container가 마지막 경계다.
- `Edit`와 `Bash(git status *)` 같은 git 명령을 함께 허용하면, git의 설정 파일을 만들어 다른 명령을 실행하게 할 수 있다. 명령을 정말로 막으려면 git도 뺀다.
- 오래 걸리는 명령의 끝을 기다리지 않고 Codex가 일을 마치면, 그 명령은 도중에 끝난다. 시도는 성공으로 남고, 결과는 서버의 [검증](#검증)이 본다.
- 인터넷 검색과 하위 agent는 껐다.

## 자원

agent를 실행할 때 쓰는 구독과 API key를 등록한다. 맞지 않게 적으면 서버가 뜨지 않는다.

```yaml
ade:
  resources:
    - name: claude-main
      type: claude-subscription   # claude-subscription, anthropic-api-key, openai-api-key
      credential: <token>         # 구독이면 아래의 setup-token, API key면 그 key
      last-day: 2027-01-31        # 쓸 수 있는 마지막 날. 없어도 된다.
      max-utilization: 0.9        # 마지막으로 읽은 사용률이 이보다 크면 초기화될 때까지 새로 시작하지 않는다. 기본값이다.
    - name: anthropic-key
      type: anthropic-api-key
      credential: <key>
      concurrency: 2              # 이 자원으로 동시에 실행할 수 있는 수. 기본은 1이다.
      budget-usd: 20              # 이 자원으로 쓸 수 있는 추정 비용의 합. API key에만 적는다.
    - name: openai-key
      type: openai-api-key
      credential: <key>
      budget-usd: 20
```

- 구독은 회사마다 하나만 등록하고, 동시에 하나만 실행한다.
- 실행하기 전에 자리와 예산을 예약한다. API key는 에이전트의 `budgetUsd`의 1.2배를 잡고, 끝나면 실제로 쓴 추정 비용으로 바꾼다. 금액 상한을 넘긴 것은 모델의 답을 받은 뒤에야 알기 때문이다. 쓴 양을 모르면(예: 실행 중에 서버가 강제로 꺼졌다, Codex를 도중에 멈췄다) 예약한 만큼 쓴 것으로 본다. agent를 띄우지 못했으면 빼지 않는다.
- 자리나 예산이 없거나, `last-day`가 끝나기 전에 에이전트의 `timeLimitMinutes`까지 실행할 수 없거나, 마지막으로 읽은 사용률이 `max-utilization`을 넘은 한도가 아직 초기화되지 않았으면 그 자원을 쓰지 않는다. 이어 맡을 에이전트(`fallback`)까지 쓸 수 있는 자원이 하나도 없으면 작업은 `QUEUED`로 기다린다. 자원마다의 이유와 다시 쓸 수 있는 시각은 `GET /tasks/<id>`의 `waiting`에서 본다. 에이전트의 `budgetUsd`가 커도 작업은 작업 하나(`task-budget-usd`)와 속한 목표에 남은 만큼으로 줄인 금액으로 예약하고, 이유도 그 금액으로 본다. 이유가 `BUDGET`이면 예산을 다 써 `budget-usd`를 올려야 하고, `RESERVED`면 다른 실행이 예약한 금액이 돌아오기를 기다리는 것이다. 화면은 쓸 자원이 모두 기간이 끝났거나 예산을 다 쓴 에이전트를 자원이 없는 것과 갈라 말한다. 한도의 초기화 시각을 읽지 못했으면 한 시간 뒤로 본다.
- 사용 한도에 걸린 자원은 초기화 시각까지 쓰지 않는다. 시각을 읽지 못했으면 한 시간 뒤에 다시 쓰고, 또 걸리면 다시 한 시간을 기다린다. 횟수는 제한하지 않는다.
- OpenAI의 API key는 잔액이 없거나 지출 상한에 닿은 것을 한도에 걸린 것으로 본다. 잠깐의 요청 제한은 Codex가 몇 분 동안 다시 시도하고, 그래도 안 되면 `FAILED`다.
- 사용률은 구독으로 agent를 실행하는 중에만 읽을 수 있다. 그 구독을 다른 곳에서 함께 쓰면 실제보다 낮게 알고 시작할 수 있다.
- 예산은 자원의 `name`으로 지금까지 쓴 것을 모두 더해 센다. 달마다 다시 시작하지 않는다. 더 쓰려면 `budget-usd`를 올린다. 이름을 바꾸면 0부터 센다.
- `credential`은 DB와 로그에 남기지 않는다. `GET /resources`로 실행 중인 수, 남은 예산, 마지막으로 읽은 한도, 마지막으로 한도에 걸린 때를 본다.

### 작업 하나에 쓰는 돈

작업 하나는 agent를 여러 번 실행한다. 처음에 한 번 하고, PR을 열기 전의 검증이나 PR의 CI가 실패하면 스스로 고친다. 그 추정 비용의 합이 `ade.worker.task-budget-usd`(기본 5달러)에 닿으면 멈춘다. 구독으로 실행해도 가격표로 계산해 똑같이 센다.

- 실행할 때마다 에이전트의 `budgetUsd`와 남은 금액 가운데 작은 것까지만 쓰게 한다. `budgetUsd`를 10으로 적어도 상한이 5면 5달러에서 멈춘다. 더 쓰게 하려면 둘 다 올린다.
- 남은 금액이 상한의 10분의 1보다 적으면 실행하지 않는다. 그만큼으로는 일을 끝내지 못하고, 도중에 멈추면 앞에서 고친 것까지 버린다.
- 상한에 닿은 작업은 `FAILED`로 끝나고, 이유에 얼마를 썼는지 적는다. PR이 열려 있으면 그대로 둔다. `retry`하거나, 이슈(PR이 있으면 PR)에 `/ade`로 시작하는 댓글을 새로 쓰면 다시 한다. 실행하지 않고 멈춘 것이면 `retry`는 앞에서 고친 것에서 이어 간다.
- 사람이 `retry`하거나 PR의 댓글로 시키면 그때부터 새로 센다. 사람이 보지 않는 사이에 쓰는 것을 막는 상한이다.
- 상한보다 더 쓸 수 있는 때가 있다. 금액을 넘긴 것은 모델의 답을 받은 뒤에야 알아 조금 넘을 수 있다. 실행 중에 서버가 멈추면 그 시도가 얼마를 썼는지 알 수 없어 세지 않는다. Codex의 연결이 도중에 끊겼다 이어진 것처럼 일부만 알면 아는 만큼만 센다.
- 이슈를 읽기만 하는 [분석](#분석)은 한 번만 실행하므로 `budgetUsd`가 상한이다.

## agent를 실행할 환경

agent는 실행 시도마다 새로 띄운 Docker container 안에서만 돈다. Docker 28 이상이 필요하다. worker를 켜기 전에 한 번 준비한다. 준비되지 않았으면 서버가 뜨지 않는다.

```
docker compose -f docker/compose.yml build agent proxy  # JDK 21, git, Claude Code, Codex가 든 image와 proxy
docker compose -f docker/compose.yml up -d --wait       # agent의 network와 허용한 주소만 이어 주는 proxy. MySQL도 함께 뜬다.
```

구독으로 실행하려면 1년 동안 쓰는 token을 만든다. 화면에 나온 주소를 browser에서 열어 로그인하면 terminal에 token이 나온다. `ade-local.yml`에 자원의 `credential`로 적는다. 서버는 이 값을 agent의 container에 환경 변수로만 넘긴다.

```
docker run --rm -it ade-agent claude setup-token
```

container에서 보이는 것과 할 수 있는 것은 이렇다.

- **파일**: 그 작업의 작업 공간만 고칠 수 있다. 서버의 clone, GitHub token, Docker socket은 없다. `git status`와 `git diff`는 시작한 commit 하나만 든 별도의 저장소로 된다.
- **network**: [`docker/proxy/allowed-hosts.txt`](docker/proxy/allowed-hosts.txt)의 주소만 연결된다. 저장소에 [`allowed-hosts`](#실행-환경)를 적었으면 그 목록 대신 모델 API와 적은 주소만이다. 부탁한 주소와 TLS에서 대는 이름(SNI)을 모두 본다. 이 컴퓨터에서 도는 다른 서버에도 연결되지 않는다. 거절한 연결은 `docker logs ade-proxy`에서 본다. `allowed-hosts`를 적은 저장소의 proxy는 `ade-proxy-1a2b3c4d5e6f`처럼 따로 있다.
- **작업 사이에 남는 것**: 받은 라이브러리만 volume(`ade-gradle-caches`, `ade-gradle-wrapper`, 다른 도구의 것은 `ade-gradle-downloads`)에 남아 다음 작업이 함께 쓴다. [실행 환경](#실행-환경)을 따로 적은 저장소의 volume은 `ade-gradle-1a2b3c4d5e6f-downloads`처럼 따로다. 검증은 agent가 바꿔 두었을지 모르는 것을 쓰지 않게 따로 받아 둔다(`ade-gradle-check-caches`처럼 `check`가 붙는다). 함께 실행하는 작업은 volume을 나눠 쓰지 않는다. 둘째부터 `ade-gradle-2-caches`처럼 따로 만들고, 처음에는 거기에 다시 받는다. `mvn install`이나 `publishToMavenLocal`로 넣은 것은 다음 container를 띄울 때 지운다. 홈 폴더의 나머지는 container와 함께 사라진다.
- **남는 위험**: agent는 자기가 쓰는 token을 읽을 수 있고, 다음 작업의 agent가 쓸 받아 둔 라이브러리를 바꿀 수 있다. 검증도 agent가 고친 코드를 실행하므로, 그 코드가 다음 검증이 쓸 라이브러리를 바꾸는 것은 막지 못한다. 그런 코드는 PR에 보인다. 허용한 주소 가운데 모델 API와 `github.com`, npm registry처럼 누구나 올릴 수 있는 곳에는 남의 계정으로도 글을 올릴 수 있어, 나쁜 지시를 따르는 agent가 token이나 코드를 내보내는 것까지는 막지 못한다. 믿는 저장소의 작업만 맡긴다.
- **agent에게 보여 주는 글**: 저장소에 권한이 있는 사람이 쓴 이슈와 댓글만이다. 그 안에서도 GitHub의 화면에 보이지 않는 HTML 주석은 뺀다. 남의 글을 옮겨 붙였을 때 모르는 지시가 넘어가지 않게 한다. 링크의 주소처럼 화면에 드러나지 않는 다른 곳의 글은 남고, 표 안의 주석도 남을 때가 있다. CI의 결과와 로그는 이 저장소의 branch에서 돈 것만 본다.
- 대상 저장소에 든 Claude Code와 Codex의 설정(hook, MCP 서버, 환경 변수, 허용 명령)은 쓰지 않는다. `CLAUDE.md`와 `AGENTS.md`는 prompt가 읽으라고 시킨다.
- 한 컴퓨터에서 서버를 둘 이상 띄우면 `ade.container.gradle-volume`을 서로 다르게 적는다. 함께 실행하는 container의 volume에는 이름 뒤에 `-2`처럼 번호가 붙으므로, 번호나 `-check`만 다른 이름은 쓰지 않는다. Gradle은 container 여럿이 cache 하나를 동시에 쓰는 것을 지원하지 않는다.
- 서버를 시작할 때, 지난번에 이 서버가 띄운 container가 남아 있으면 지운다.

Maven Central 대신 mirror를 쓰려면 주소를 설정하고, proxy가 그 주소를 허용하게 다시 띄운다.

```yaml
ade:
  container:
    maven-central-mirror: https://mirror.example.com/maven2/
    memory: 4g     # container 하나의 memory 상한. 함께 실행하는 수만큼 쓸 수 있다.
```

```
echo 'ADE_EXTRA_ALLOWED_HOSTS=mirror.example.com' >> docker/.env
docker compose -f docker/compose.yml up -d --wait
```

`docker/.env`는 commit하지 않는다. compose가 띄울 때마다 읽으므로 한 번만 적으면 된다.

### 실행 환경

아무것도 적지 않은 저장소에는 JDK 21과 [테스트용 DB](#테스트용-db)가 있고, Gradle과 Maven의 저장소, `github.com`에 연결된다. 다른 언어나 도구를 쓰는 저장소에는 설치하는 명령과 라이브러리를 받을 주소를 적는다.

```yaml
ade:
  repositories:
    - name: owner/web
      base-branch: main
      setup: mise use --global node@24
      allowed-hosts: [registry.npmjs.org]
      checks:
        - paths: ["."]
          run: |
            npm ci
            npm test
```

`setup`은 서버가 그 저장소의 첫 작업을 시작하기 전에 한 번 실행한다. 설치한 것은 남겨 두고 다음 작업과 검증이 함께 쓴다. 명령을 고치거나 `ade-agent` image를 새로 만들면 다음 작업에서 다시 설치한다. 30분 안에 끝나야 하고, 실패하면 작업이 `FAILED`로 끝난다. 명령의 출력은 서버의 로그에 있다.

| 쓰는 것 | `setup` | `allowed-hosts` |
| --- | --- | --- |
| Node(npm, pnpm) | `mise use --global node@24` | `registry.npmjs.org` |
| Node(yarn) | `mise use --global node@24` | `registry.npmjs.org`, `registry.yarnpkg.com` |
| Python(pip, uv) | `mise use --global python@3.14 uv` | `pypi.org`, `files.pythonhosted.org` |
| Go | `mise use --global go@1.25` | `proxy.golang.org`, `sum.golang.org` |
| Java의 다른 버전 | `mise use --global java@temurin-25` | 적지 않는다 |
| Maven(`mvnw`가 없는 저장소) | `mise use --global maven@3.9.11` | 적지 않는다 |
| Ubuntu의 package | `apt-get update && apt-get install -y ffmpeg` | |

- [mise](https://mise.jdx.dev)는 언어와 도구를 버전대로 설치하는 프로그램이다. `setup`에서 바로 쓸 수 있고, [여기 있는 것](https://mise.jdx.dev/registry.html)을 같은 방법으로 설치한다. ADE에서 돌려 본 것은 Node, Python, Go 1.25, Java 17과 25다. mise를 쓰지 않아도 된다. root로 실행하는 bash라 `apt-get`, `curl`, `npm install --global`이 모두 된다. 여러 줄로 적으면 실패한 줄에서 멈춘다.
- **agent가 도는 container에서 설치하지 않는 까닭**: 거기에는 root 권한이 없고 허용한 주소에만 연결된다. 그것을 풀면 격리가 없어진다. agent가 바꿔 둔 도구를 다음 작업과 검증이 쓰게 되는 것도 막는다. 그래서 `setup`은 따로 띄운 container에서 agent보다 먼저 돌고, 거기에는 대상 저장소의 코드와 token이 없다. 밖으로 나가는 길은 막지 않는다. 믿는 명령만 적는다. token이나 비밀번호는 적지 않는다. 설치한 것에 남으면 agent가 읽을 수 있다.
- `setup`에서는 저장소의 파일을 볼 수 없다. `npm ci`나 `pip install -r requirements.txt`는 `checks`에 적는다. agent도 필요하면 스스로 한다. 받은 것은 volume에 남아 다음부터 빠르다.
- `setup`을 저장소가 아니라 서버의 설정에 두는 것은 [검증](#검증)의 명령과 같은 까닭이다. agent가 고칠 수 없어야 한다.
- `allowed-hosts`에는 작업하는 동안 agent와 검증이 연결할 주소를 적는다. 이 저장소에만 열리고, 적으면 기본 목록은 쓰지 않는다. Gradle도 쓰는 저장소면 [`allowed-hosts.txt`](docker/proxy/allowed-hosts.txt)에서 필요한 주소를 함께 적는다. 주소를 하나씩 적고, `*`는 쓰지 못한다. `ADE_EXTRA_ALLOWED_HOSTS`는 `allowed-hosts`를 적은 저장소에 적용되지 않는다.
- 라이브러리가 설치되면서 다른 곳에서 파일을 받으면(예: Cypress, Playwright의 browser) 그 주소도 적는다. `docker logs`에서 그 저장소의 proxy가 거절한 주소를 볼 수 있다. proxy의 이름은 `docker ps --filter label=ade.proxy`로 찾는다. git 주소로 적은 의존성은 `github.com`이 있어야 한다.
- **저장소를 화면에서 등록할 때**(`ade.mode=app`): 저장소마다 적는 대신 `ade.setup-profiles`에 이름을 붙여 적어 두고, 프로젝트의 **설정**에서 이름을 고른다(실행 환경). 화면에서는 명령을 적을 수 없다. root로 실행하는 명령이라, 서버를 관리하는 사람만 정한다. 고르지 않으면 `ade-agent`를 그대로 쓴다. 프로젝트의 설정에는 저장할 때의 내용이 남으므로, 여기를 고치면 서버를 다시 켠 뒤 설정도 다시 저장한다.

  ```yaml
  ade:
    setup-profiles:
      node-24:                                   # 50자까지의 이름
        setup: mise use --global node@24
        allowed-hosts: [registry.npmjs.org]
      our-image:
        image: our-ade-agent
  ```

  자주 쓰는 환경은 적지 않아도 있다. `node-24`, `python-3.14`, `go-1.25`, `java-17`, `java-25`, `gradle-java-17`, `gradle-java-25`, `maven-3.9`다. 설치하는 명령은 위의 표와 같다. 연결할 주소에는 위의 표의 것과 함께 Gradle과 Maven의 저장소, `github.com`도 있다. 저장소가 둘 이상을 쓰면 `java-17+node-24`처럼 이어 적은 이름을 서버가 제안한다. 같은 이름을 `setup-profiles`에 적으면 그것을 쓴다.

  등록한 설정이 도는지 확인하는 container는 작업의 것과 따로 하나 더 뜬다. memory가 `ade.container.memory`만큼 더 든다.
- 언어가 다른 저장소를 함께 맡기면 역할과 도구를 맞춘 에이전트를 저마다 등록하고, 저장소의 `default-agent`에 적는다. 기본 `allowedTools`에는 Gradle, Maven, Node, Python, Go의 명령이 있다. 다른 것을 설치했거나 `allowedTools`를 직접 적으면 `Bash(cargo *)`처럼 그 저장소의 명령을 넣는다. 없으면 agent가 테스트를 돌려 보지 못하고 서버의 검증이 처음 확인한다.
- **Go**: 10MB쯤 넘는 라이브러리와 `go.mod`가 정한 다른 버전의 Go는 `proxy.golang.org`가 `storage.googleapis.com`으로 넘겨 준다. `storage.googleapis.com`에서 `Forbidden`으로 실패하면 그 주소도 `allowed-hosts`에 적는다. 누구나 자기 저장 공간을 만들 수 있는 주소라, 필요한 저장소에만 적는다.
- **Java**: `mise use`로 고른 버전으로 Gradle과 Maven도 돈다. Gradle이 그 버전에서 돌지 못하면(예: Gradle 8과 Java 25) JDK 21로 돌고 compile과 테스트만 그 버전으로 하게 둔다. 저장소의 toolchain이 찾는 자리에 연결하면 된다. `gradle-java-25`가 하는 일이다: `mise install java@temurin-25 && mkdir -p /usr/lib/jvm && ln -s "$(mise where java@temurin-25)" /usr/lib/jvm/25`.
- **Maven**: `./mvnw`와 `mvn` 모두 설정 없이 proxy를 거쳐 받는다. 서버가 `~/.m2/settings.xml`과 `MAVEN_OPTS`에 적어 둔다. `checks`에서 `MAVEN_OPTS`를 바꾸거나 `--settings`로 다른 파일을 쓰면 proxy의 설정이 빠지므로 거기에도 적는다.
- JDK 21은 `setup`과 상관없이 늘 있다. Codex의 허용 명령을 맞춰 보는 hook과 테스트용 DB가 쓴다.
- 설정에서 뺀 저장소의 설치한 것과 proxy는 서버를 다시 켤 때 지운다. 받은 라이브러리의 volume은 남는다.
- 직접 만든 image를 쓰려면 `ade-agent`를 `FROM`으로 하는 image를 만들어 저장소의 `image`에 적는다. `ENTRYPOINT`는 바꾸지 않는다. `setup`과 함께 적으면 그 image에 설치한다.

## 검증

agent가 끝나면 서버가 정해 둔 명령을 직접 실행한다. agent가 테스트를 통과했다고 적은 말은 믿지 않는다. 하나라도 실패하면 commit과 push 없이 `FAILED`로 끝나고, 실패한 명령, 실패한 테스트의 이름, 출력의 끝부분이 `failureReason`에 남는다.

```yaml
ade:
  repositories:
    - name: owner/name
      base-branch: main
      checks:
        - paths: [libs/common, gateway]  # 이 가운데 파일이 바뀐 폴더에서만 실행한다. 저장소 전체면 ["."]다.
          run: ./gradlew test            # 그 폴더 안에서 실행한다.
          time-limit: 15m                # 한 번 실행하는 시간의 상한. 기본값이다.
        - paths: [auth, order]
          depends-on: [libs/common]      # 이것이 바뀌면 paths의 폴더가 그대로여도 모두 실행한다.
          run: ./gradlew test
        - paths: [e2e]
          depends-on: [order]
          run: ./gradlew test
```

- 대상 저장소가 아니라 이 서버의 설정에 둔다. 저장소에 두면 agent가 자기를 검증하는 명령을 고칠 수 있다.
- agent와 같은 [실행 환경](#실행-환경)과 제한으로 새 container를 띄운다. agent의 token은 넣지 않는다.
- `run`은 여러 줄로 적을 수 있다. 한 줄이라도, pipe의 한쪽이라도 실패하면 거기서 멈추고 실패로 본다(`bash`의 `set -eo pipefail`). `&&`로 이은 명령은 앞쪽이 실패해도 멈추지 않으므로 줄을 나눠 적는다.
- commit될 내용만으로 확인하려고, 시작하기 전에 `.gitignore`가 빼는 파일(예: `build/`)을 지운다.
- 라이브러리나 Gradle을 받다가 연결이 끊기거나 호출 한도(429)에 걸려 실패했으면 고친 코드의 잘못으로 보지 않는다. 기다렸다가 그 검증만 다시 한다. 그동안 작업은 `RUNNING`이고 취소할 수 있다. `outage-limit`이 넘으면 `FAILED`로 끝내고, 다시 맡기면 agent를 실행하지 않고 검증부터 한다. Gradle, Maven, npm, pnpm, yarn, pip, uv, go의 문구로 알아본다. Gradle plugin 자체를 받지 못한 것, pip이 목록을 받다가 받은 429와 503, 3.3 버전의 `mvnw`가 Maven을 받지 못한 것은 문구가 다른 실패와 같아 가리지 못하고 검증 실패로 끝낸다. 다른 도구의 것도 그렇다.
- agent가 폴더째 지웠으면 그 폴더에서는 실행하지 않는다. 통과한 검증으로 적지도 않는다.
- `depends-on`에는 그 폴더들이 함께 쓰는 폴더나 파일을 적는다. 이어진 것도 따라간다. 위의 설정에서 `libs/common`을 고치면 `libs/common`, `auth`, `order`, `e2e`를 차례로 검증한다. 적지 않으면 공통 library를 고쳤을 때 그것을 쓰는 서비스는 PR이 열린 뒤 CI가 처음 확인한다. agent에게도 이 관계를 알려 스스로 돌려 보게 하므로, 기대는 폴더가 많으면 에이전트의 `timeLimitMinutes`도 넉넉히 둔다.
- 빌드 파일을 읽어 관계를 스스로 찾지는 않는다. 관계가 바뀌면 여기도 고친다. 글자 그대로 비교하므로 `*`는 쓸 수 없다. 기준 branch에 없는 이름은 `./gradlew preflight`가 알려 준다.
- 실패하면 push하지 않고, 실패한 검증의 출력을 agent에 알려 주어 이어서 고치게 한다. 작업이 `QUEUED`로 돌아가 새 시도로 실행되므로 token을 한 번 더 쓰고, 검증은 처음부터 다시 한다. 작업마다 `ade.worker.max-fixes`(기본 2)번까지고, 다 쓰면 `FAILED`로 끝내고 사람을 기다린다. PR의 댓글로 새로 시키면 그 뒤부터 다시 센다. 0이면 고치지 않고 바로 `FAILED`다.
- 이어서 고칠 때는 앞의 시도가 고친 파일이 그대로 있다. 그사이 기준 branch가 바뀌었거나(사람의 답을 기다렸던 일은 빼고) 도중에 끝난 시도가 있으면 처음부터 하되, 실패한 출력은 알려 준다.
- 적은 순서대로 하나씩 실행하고, 하나가 실패하면 나머지는 실행하지 않는다. library처럼 다른 것이 기대는 폴더를 앞에 적으면 원인에 가까운 실패가 먼저 나온다.
- 바뀐 파일에 맞는 `checks`가 없으면 검증 없이 넘어간다. 설정에 하나도 없는 것인지 바뀐 파일에 맞는 것이 없는 것인지를 PR 본문과 작업의 화면(근거)에 적는다.
- `test -f README.md`처럼 파일이 있는지 보거나 글을 찍기만 하는 명령뿐이면, 통과해도 코드를 실행해 보지는 않았다고 함께 적는다.
- DB가 필요한 테스트도 돈다. 테스트가 Testcontainers로 띄우는 `mysql:8.4`만 된다([테스트용 DB](#테스트용-db)). 다른 DB나 `docker` 명령이 필요한 테스트는 PR이 열린 뒤 대상 저장소의 CI에 맡긴다.
- JDK 21 말고 다른 언어나 도구가 필요하면 저장소의 `setup`에 적는다([실행 환경](#실행-환경)).

### 테스트용 DB

대상 저장소의 테스트가 Testcontainers로 `mysql:8.4`를 띄우면, agent를 실행할 때도 검증할 때도 그대로 돈다. 테스트를 고치거나 설정을 더하지 않아도 된다.

- container 안에 진짜 Docker는 없다. Docker처럼 답하는 작은 서버([`TestDatabases.java`](docker/agent/test-database/TestDatabases.java))가 같은 container 안에서 `mysqld`를 띄운다. container의 권한과 network는 그대로다.
- MySQL은 공식 image의 것이고, 테스트가 띄울 때마다 새 DB다. 1초쯤 걸린다.
- Testcontainers의 `MySQLContainer`로 띄운다. 계정과 database의 이름, `mysqld`의 option, `withConfigurationOverride`, `withInitScript`가 된다.
- container 안에서 명령을 실행하는 것(`execInContainer`), Docker network, 재사용(`withReuse`), `docker compose`, DB를 처음 만들 때 정하는 설정(`lower_case_table_names`, `innodb_page_size`)을 기본값과 다르게 하는 것은 되지 않는다. 대부분 테스트의 오류에 이유가 나온다. `GenericContainer("mysql:8.4")`는 뜨기를 기다리는 방법이 맞지 않아 시간 초과로 실패한다.
- Docker가 없으면 건너뛰게 한 테스트(`@Testcontainers(disabledWithoutDocker = true)`)도 이제 돈다. PostgreSQL처럼 여기서 띄울 수 없는 것을 쓰면 실패하므로, 그런 저장소는 `run`의 첫 줄에 `unset DOCKER_HOST`를 적어 전처럼 건너뛰게 한다.
- memory는 하나에 300MB쯤 더 든다. Spring의 context가 여럿이면 그만큼 뜬다. 게임 스토어(`esd-platform`)에서는 한꺼번에 5개까지 떴고 `memory: 4g` 안에서 돌았다. 모자라면 테스트의 process가 죽으므로 `ade.container.memory`를 올린다.
- 무엇을 거절했는지는 container 안의 `/tmp/ade-test-databases.log`에 있다. container와 함께 사라진다. agent가 `pkill java`처럼 모든 Java를 끝내면 이 서버도 끝나, 그 실행에서는 DB를 더 띄우지 못한다. 검증은 새 container라 상관없다.

## 화면

서버를 켜고 이 컴퓨터의 browser로 <http://localhost:8080>을 연다. 로그인은 없다. 서버를 켠 컴퓨터에서만 열린다. 다른 기기에서도 쓰려면 [로그인](#로그인)을 켠다. 화면의 말은 메뉴와 버튼, 상태의 이름까지 한국어다. 왼쪽에 메뉴가 있고, 좁은 화면에서는 위로 올라간다.

- **할 일**(`/ui/inbox`): 사람이 해야 다음으로 가는 것만 모았다. 메뉴의 수가 할 일의 수다. 묶음마다 오래 기다린 것부터 50개까지 보이고, 읽었다고 사라지지 않고 해결되면 사라진다. 메뉴의 수, 첫 화면의 "내 할 일", 프로젝트마다의 할 일은 언제나 같은 것을 센다.
  - 질문: 답할 [질문](#질문에-답하기). 그 자리에서 답한다.
  - 분석: 검토할 제안이 남은 [분석](#분석)("검토")과, 제안 없이 질문만 낸 분석("답변"). 질문만 낸 것은 같은 이슈를 새로 분석하거나 작업으로 맡기면 사라지고, 새 분석이 실패하거나 취소되면 다시 나온다. 답하지 않을 것이면 "그만두기"를 누른다. 실패한 분석은 넣지 않는다. **분석**에서 본다.
  - 멈춘 일: 실패한 작업. "다시 시도"나 "그만두기"를 누른다. 같은 일을 새로 맡겼으면 나오지 않는다. 취소했거나, PR을 닫았거나, 바꿀 것이 없었는지 [확인하지 못해](#바꿀-것이-없었으면) 다른 작업을 막고 있는 작업도 있다. 기다리는 작업이 여럿이어도 막고 있는 작업 하나로 세고, 기다리는 작업을 한 번에 취소할 수 있다. 맡을 에이전트가 등록되지 않아 기다리는 작업도 여기에 있다. 화면에 적힌 이름으로 에이전트를 추가하면 시작한다. 기본 에이전트가 분석만 하는 것이면 기본 에이전트를 바꾼다. 막힌 프로젝트와 서버가 멈춘 자동 병합도 여기에 있다.
  - PR: 사람이 검토할 PR. CI가 도는 동안과 고치는 동안에는 나오지 않는다. 자동 병합을 켰으면 사람에게 넘겼거나 사람이 풀어야 이어지는 것(CI를 더 고치지 않음, 목표가 아닌 PR의 충돌, 기준 branch의 CI 실패, 한 시간 넘게 읽지 못함)만 그 이유와 함께 나온다. 병합한 뒤 기준 branch의 CI가 실패한 PR도 고쳐지거나 일주일이 지날 때까지 나온다. 여럿이면 기준 branch마다 먼저 실패한 하나만이다. 멈추거나 막힌 프로젝트의 PR은 GitHub에서 읽지 않으므로 나오지 않는다.
- **작업**(`/ui/tasks`): 작업의 목록. `ade.mode=local`이면 저장소마다 할 일이 몇 개인지도 보인다. 작업의 상태가 마지막으로 바뀐 것부터다. PR이 병합되거나 닫힌 때는 보지 않는다. 저장소와 상태로 거르고, 5초마다 스스로 새로 고친다.
- **작업 하나**(`/ui/tasks/<id>`): 실패한 이유나 기다리는 이유, PR과 CI, 사람에게 물은 것과 답, 시도마다 agent의 마지막 응답과 검증의 결과와 쓴 token. 에이전트가 일하는 동안에는 마지막으로 한 일과 그때, 지금까지 한 일의 수가 맨 위에 있다. 도구를 쓰려고 한 것만 세므로 오래 생각하는 동안에는 시간만 흐르고, 허용하지 않아 거절된 명령도 든다. **근거**에는 결과를 누가 확인했는지를 agent의 말, ADE의 검증, GitHub의 CI, 병합 전 리뷰, 병합, 병합한 뒤의 CI로 나누어 보인다. 확인하지 않은 것은 통과했다고 하지 않고 왜 하지 않았는지 적는다. 에이전트가 쓴 글은 Markdown으로 그리고(HTML은 글자로, 그림은 link로 보인다) 길면 접는다. 쓴 그대로의 글은 "원문"에 있다. 여기서 [질문](#질문에-답하기)에 답하고, "취소"나 "다시 시도"를 누른다. 규칙은 API의 `cancel`, `retry`와 같다. 다시 맡길 수 있으면 그러기 전에 지금까지 쓴 추정 비용과 새로 셀 상한, 검증부터 할지 에이전트를 다시 실행할지, 같은 이슈에 맡긴 다른 일, 이 작업을 기다리게 될 작업을 보여 준다. 남은 결과가 있는지 작업을 실행하지 않는 서버는 모르므로 시작할 때 정한다고 적는다. 실패한 작업을 다시 맡기지 않을 것이면 "그만두기"를 누른다. `CANCELED`가 되고, 나중에 다시 맡길 수 있다. API에는 없다.
- **분석**(`/ui/analyses`): [분석](#분석)의 목록. 새로 맡긴 것부터다. 수락할지 제외할지 정하지 않은 제안이 있거나 질문만 내고 답을 기다리는 것만 거를 수 있다("제안 검토"). `ade.mode=app`이면 프로젝트 하나의 것만 볼 수 있다(`?project=<id>`). 분석이 하나도 없으면 왜 없는지와 어디로 가면 되는지 알려 준다.
- **분석 하나**(`/ui/analyses/<id>`): 요약과 질문, 제안마다 지시와 묶은 이유와 근거 파일. 여기서 질문에 답하고, 제안을 그대로 맡기거나("수락") 고쳐서 맡기거나("수정해서 수락") 버리고("제외"), 분석을 취소한다. 제안 없이 질문만 냈으면 모두 답하고 그 답을 넘겨 이어서 분석한다("답하고 분석"). 규칙은 API와 같다. 지금 맡길 수 없는 제안에는 버튼 대신 이유가 보인다. 제안의 순서 대신 다른 작업을 기다리게 하는 것(`after`)은 API로만 한다.
- **에이전트**(`/ui/agents`): 등록한 에이전트마다 모델과 역할과 쓰는 곳, 자원마다 실행 중인 수와 예산과 마지막으로 읽은 구독 한도. 에이전트를 등록한다("에이전트 추가"). 실행기는 지금 쓸 자원이 있는 것부터 보인다. 자원은 설정 파일에만 적고, 인증 정보는 보이지 않는다.
- **에이전트 하나**(`/ui/agents/<이름>`): 마지막 버전의 내용, 쓰는 프로젝트와 거기서 맡는 일(작업, 분석, 병합 전 검토), 기다리는 작업과 분석의 수, 버전마다 바뀐 것. `ade.mode=app`이면 내 작업 공간의 프로젝트와 작업만 보이고 센다. 여기서 고친다("수정"). 규칙은 [API](#api)와 같고, 셋만 다르다.
  - 새로 등록할 때 이미 있는 이름이면 고치지 않고 거절한다.
  - 고치는 화면을 연 뒤에 새 버전이 생겼으면 저장하지 않고, 지금 버전에서 바뀌는 것을 보여 준다. 다시 저장하면 받는다.
  - 고칠 때 쓸 수 있는 도구를 비우면 거절한다. 기본값으로 되돌리려면 **기본 도구로 되돌리기**를 누른다. 저장하지 않고 도구만 채워, 지금 버전보다 늘고 주는 것을 보여 준다. 새로 등록할 때는 비우면 기본값이다.
- 이슈를 바로 작업으로 맡기고 PR을 검토하는 것은 GitHub에서 한다([이슈에 댓글로 맡기기](#이슈에-댓글로-맡기기)). 분석도 이슈의 [댓글](#댓글로-분석하기)이나 API로 시작한다.
- 작업에는 이슈의 제목이 함께 보인다. 화면마다 GitHub를 부르지 않게 서버에 적어 둔 것이다. 처음 맡긴 이슈는 1분쯤 번호만 보일 수 있다. 멈추거나 막힌 프로젝트의 것은 이슈의 화면을 열거나 다시 시작할 때까지 그렇다. GitHub에서 제목을 바꾸면 ADE에서 그 이슈가 있는 화면(`ade.mode=app`)을 열 때 따라간다.
- 작업 하나에는 저장소(프로젝트의 개요)로 가는 link와 **← 검토 중 목록으로**처럼 떠난 화면으로 돌아가는 link가 따로 있다. 고른 상태와 쪽, 눌렀던 줄로 돌아간다. 주소로 바로 열어 어디서 왔는지 모르면 그 프로젝트의 작업 목록이다(`ade.mode=local`이면 그 저장소로 거른 것).
- 칸에 적거나, 글을 고르거나, 버튼 위에 있는 동안에는 새로 고치지 않는다. 적던 것이 사라지거나 누르려던 버튼이 바뀌지 않게 하려는 것이다. 10초가 지나면 언제의 내용인지 화면 아래에 보이고, 그사이 제목이나 상태나 버튼이 바뀌었으면 새 tab에서 여는 link("새 내용 보기")가 나온다. 끝나면 바로 새로 고친다.

저장소를 GitHub App으로 연결하는 서버(`ade.mode=app`)에는 아래의 화면이 더 있다. 저장소를 가져와 첫 PR을 받을 때까지 browser만으로 한다. **가져오기**, **시작**, **작업 시작** 세 번이면 되고, 고르고 적는 칸은 접어 둔다.

- **프로젝트**(`/ui/projects`): 첫 화면이다. 맨 위에서 내 할 일, ADE 진행 중, 대기 중을 센다. 그 아래에 가장 오래 기다린 할 일 다섯 개가 있고, 나머지는 **할 일**에 있다. "진행 중인 작업"에는 ADE가 하고 있는 것과 기다리는 것이 10개씩까지 보인다. 할 일도 진행 중인 작업도 없으면 이어서 할 것이 있는 프로젝트로 안내한다. 상태마다의 수는 "모든 상태"를 펼치면 있고, 누르면 **작업**에서 모두 본다. 프로젝트마다 할 일의 수와 그 이유, 마지막 활동, 자동 병합이 켜져 있는지 보이고, 막힌 것은 그 이유가 보인다. 보관한 프로젝트는 맨 아래의 "보관됨"에 접혀 있다. 왼쪽 메뉴에도 보관하지 않은 프로젝트가 있어 어느 화면에서든 바로 간다. 좁은 화면에서는 그 목록이 보이지 않는다.
- **저장소 가져오기**(`/ui/projects/import`): App을 설치한 계정에서 저장소를 골라 프로젝트로 등록한다. 저장소의 관리자만 할 수 있다. 가져오기만 해서는 아무 일도 시작하지 않는다.
- **설정**(`/ui/projects/<id>/settings`): 저장소를 가져오면 여기로 온다. 서버가 저장소의 파일을 읽어 기준 branch, 실행 환경, 검증 명령을 채우고, 실행할 명령과 연결할 주소를 보여 준다. **시작**을 누르면 격리한 container에서 검증을 한 번 실행하고, 통과하면 바로 일을 맡을 수 있다. 맨 위에 실행할 테스트가 없으면 따로 빌드하는 하위 폴더를 3단계까지 찾아, 바뀐 폴더와 거기에 기대는 폴더만 검증하게 채운다. 테스트를 찾지 못하면 그렇게 알리고, 그대로 시작하면 서버의 검증 없이 PR을 연다. 저장소를 읽지 못했을 때는 검증 명령을 적거나 "검증 없이 PR 열기"를 골라야 시작한다. 맞지 않으면 "수정"이나 "다른 브랜치 사용"을 연다. 검증을 더하려면 "검증 추가"를 열고, 분석 에이전트와 실행 환경과 "검증 없이 PR 열기"는 "고급 설정"에 있다. 쓰던 프로젝트의 설정을 고쳐도 통과한 뒤에 바뀐다. 저장했지만 아직 쓰지 않는 설정(적용 전)이 있으면 쓰는 설정과 달라진 것만 나란히 보인다. 확인을 통과한 것은 **v3 적용**으로 바꾼다.
- **개요**(`/ui/projects/<id>`): 다음에 할 일이 맨 위에 있다. 권한을 잃어 막혔으면 이유와, GitHub에서 다시 연결하고 확인하는 버튼("다시 확인")이 여기에 있다. 다시 확인하면 App의 설치 전체를 보므로 같은 설치의 다른 프로젝트도 볼 수 없게 됐으면 막힌다. 어느 프로젝트를 함께 확인하는지 누르기 전에 적혀 있고, 누른 뒤에는 풀리거나 막힌 프로젝트가 보인다. 풀리는 것은 누른 프로젝트뿐이다. 잠시 멈추고("일시 중지") 다시 시작하는 것도 여기서 한다. 멈춘 프로젝트는 멈춘 동안 저장한 새 설정이 확인을 통과해도 저절로 바꾸지 않는다. **v2로 다시 시작**은 쓰던 설정으로, **v3 적용하고 시작**은 새 설정으로 시작한다. 화면을 연 뒤에 설정이 바뀌었으면 거절하고 다시 보여 준다.
- **이슈**(`/ui/projects/<id>/issues`): GitHub의 열린 이슈와 거기에 맡긴 일. **작업 시작**을 누르면 기본 에이전트가 이슈의 내용대로 한다. 지시, 에이전트, 범위, 순서를 정하거나 분석을 맡기려면 이슈를 연다. 거기서 무엇으로 검증할지도 맡기기 전에 본다(검증). 버튼을 두 번 눌러도 한 번만 접수한다. 이미 맡긴 작업이나 분석이 있는 이슈에는 **작업 시작**이 없다. 이슈를 열면 무엇이 있고 어디로 가면 되는지 보이고, **따로 작업 시작**을 누르면 따로 맡긴다. 이슈 전체를 맡은 작업이 진행 중이면 범위를 적어야 한다. 화면을 연 뒤에 맡긴 일이 생겼으면 접수하지 않고 다시 보여 준다. 저장소에 권한이 없는 사람이 쓴 이슈는 맡길 수 없다. GitHub를 부르는 화면이라 스스로 새로 고치지 않는다.
- **작업**과 **PR**(`/ui/projects/<id>/tasks`, `/pulls`): 그 프로젝트의 것만 모아 본다. PR 옆에 스스로 병합했는지, 사람에게 넘긴 이유가 보인다.
- **자동 병합**(`/ui/projects/<id>/auto-merge`): [스스로 병합하기](#스스로-병합하기)를 켜고 끄고, 규칙과 리뷰할 에이전트를 정한다. 넘긴 PR과 스스로 병합한 PR을 모아 보고, 멈췄으면 그 이유를 본다. 다시 켜지 않을 것이면 **끈 채로 두기**를 누른다.

상태는 사람이 볼 일로 묶어 API의 `status`와 다르다.

| 화면 | 뜻 |
| --- | --- |
| 대기 중 | `QUEUED` |
| 실행 중 | `RUNNING`, `PUSHED` |
| 답변 필요 | `ASKED`. 사람에게 물었고 답을 기다린다. |
| 검토 중 | `PR_OPENED`이고 PR이 열려 있다. |
| 실패 | `FAILED` |
| 종료 | PR이 병합됐거나 닫혔다. 또는 `NO_CHANGES`, `CANCELED`다. 줄마다 병합됨, 닫힘, 변경 없음, 취소됨으로 보인다. |

이 컴퓨터의 browser로 연 다른 사이트가 이 서버를 몰래 쓰지 못하게, 화면과 API가 함께 두 가지를 거절한다(403, `ADE-040`).

- 주소의 이름이 `localhost`, `127.0.0.1`, `[::1]`이 아닌 요청. 앞에 다른 이름의 proxy를 두면 열리지 않는다.
- 다른 사이트의 화면에서 보낸, 무엇을 바꾸는 요청. `curl` 같은 명령은 그대로 된다.

### 로그인

`ade.mode: app`으로 켜면 GitHub로 로그인한 운영자만 쓴다. 적지 않으면 `local`이고 위와 같다. 켜는 순서는 [running.md](docs/running.md#github-app으로-켜기)에 있다.

| 설정(`ade.app`) | 뜻 |
| --- | --- |
| `base-url` | browser로 여는 이 서버의 주소. `https`여야 하고, 이 컴퓨터의 주소일 때만 `http`도 된다. `Host`가 이 주소가 아닌 요청은 403(`ADE-053`)이다. 앞의 proxy가 붙이는 `X-Forwarded-*`는 읽지 않는다 |
| `slug` | GitHub App의 주소에 나오는 이름. 저장소를 연결할 때 App의 설치 화면으로 보낸다 |
| `client-id`, `client-secret` | GitHub App의 것. 로그인에 쓴다 |
| `operator-id` | 로그인할 수 있는 한 사람의 GitHub 숫자 id. 이름이 같아도 id가 다르면 거절한다 |
| `web-url` | GitHub의 주소. 기본값은 `https://github.com`이다 |

- 로그인하지 않았으면 화면은 로그인으로 보내고, API와 지표는 401(`ADE-050`)이다. `/actuator/health`만 열려 있다.
- 무엇을 바꾸는 요청에는 CSRF token도 있어야 한다. 화면의 form에는 들어 있다. JSON으로 부르면 `GET /api/v1/session`이 알려 주는 header의 이름과 token을 같은 session의 cookie와 함께 보낸다. 없으면 403(`ADE-053`)이다.
- 로그인과 GitHub의 사용자 token은 서버의 memory에만 있다. 로그아웃하거나, 화면을 닫고 30분이 지나거나, 서버를 끄면 사라진다. token의 기한(8시간)이 지나면 서버가 새로 받는다.

## API

```
curl -X POST localhost:8080/tasks -H 'Content-Type: application/json' \
  -d '{"repo":"owner/name","issue":12}'
curl localhost:8080/tasks/<id>
curl -X POST localhost:8080/tasks/<id>/cancel
curl -X POST localhost:8080/tasks/<id>/retry
curl localhost:8080/resources
```

작업 하나는 PR을 최대 하나 만든다. 이슈 하나를 PR 여럿으로 나누려면 범위를 나눠 작업을 여러 개 맡긴다.

```
curl -X POST localhost:8080/tasks -H 'Content-Type: application/json' -d '{
  "repo": "owner/name", "issue": 12,
  "scope": "auth",
  "instruction": "auth 모듈만 고친다. 다른 모듈은 건드리지 않는다."
}'
```

- `scope`: 범위의 짧은 이름. 영문 소문자, 숫자, `-`로 50자까지다. 없으면 이슈 전체다.
- `instruction`: agent에 이슈 내용과 함께 넘길 지시. 4000자까지다.
- `agent`: 맡을 [에이전트](#에이전트)의 이름. 없으면 그 저장소의 `default-agent`, 그것도 없으면 `ade.default-agent`다. 등록되어 있지 않거나, 실행기가 `SPRING_AI`거나, 코드를 고칠 도구가 없으면 422다.
- `after`: 먼저 끝나야 할 작업의 id. 하나면 `"tsk_1"`, 여럿이면 `["tsk_1", "tsk_2"]`로 적고 50개까지다. 그 작업들의 PR이 모두 병합되면 그때의 기준 branch에서 시작한다. 이미 있는 작업만 적을 수 있고, 하나라도 저장소나 기준 branch가 다르거나 이슈와 `scope`가 같으면 422다. 돌려주는 작업의 `after`는 하나여도 배열이고, 없으면 빈 배열이다.
- `acknowledged`: 이 이슈에 이미 맡긴 일 가운데, 보고도 따로 맡기려는 것의 목록. `tsk_1a2b:PULL_REQUEST`처럼 409의 `detail`에 나온 값을 그대로 적는다. 500개까지다. [이미 맡긴 일과 겹칠 때](#이미-맡긴-일과-겹칠-때)만 적는다.

여러 작업을 이어서 하려면 앞의 작업의 id를 `after`에 적어 미리 맡겨 둔다. 사람은 PR을 병합하기만 하면 된다. 서로 상관없는 둘을 함께 하고 그 둘이 끝난 뒤에 하나를 더 하려면, 마지막 작업의 `after`에 둘을 적는다.

- 앞의 작업이 `NO_CHANGES`로 끝나면, 정말 바꿀 것이 없었는지 [확인했을 때만](#바꿀-것이-없었으면) 다음 작업을 시작한다. 확인하지 못했으면 기다린다. 사람이 앞의 작업을 끝난 것으로 하거나(`accept`), 이슈 전체를 맡긴 작업이면 그 이슈에 `/ade`로 새로 맡기면 이어 간다.
- 앞의 작업이 실패하거나 취소되면 기다린다. 앞의 작업을 `retry`해 PR이 병합되면 이어 간다. PR을 병합하지 않고 닫아도 기다린다. PR을 다시 열어 병합하거나, 뒤의 작업을 취소하고 새로 맡긴다. 같은 이슈와 `scope`를 나중에 맡은 작업이 있어도 저절로 잇지 않는다.
- 기다리는 동안 `waiting`의 `after`에 아직 끝나지 않은 앞의 작업들과 그 PR의 상태가 보인다. 병합은 1분 안에 알아챈다.
- 앞의 작업이나 그 앞의 작업이 하나라도 멈춰 있으면 `waiting`의 `stoppedBy`에 멈춘 작업들이 있다. 기다리는 것이 없으면 `after`와 `stoppedBy`는 빈 배열이다. 화면의 목록에는 "앞 작업 멈춤"과 이유가 보인다.
- 이어서 맡기지 않은 작업은 함께 실행된다. 같은 곳을 고치면 먼저 병합한 PR 때문에 나머지가 [충돌](#pr이-충돌하면)한다. 같은 곳을 고칠 것이 보이면 `after`나 [댓글](#댓글로-순서-정하기)로 잇는다.

`waiting`의 `disk`가 있으면 디스크가 모자라 기다린다. 이미 실행하던 것은 끝까지 한다. `requiredMb`만큼 남으면 저절로 시작한다. 현황 화면과, 이슈의 댓글로 맡겼을 때의 답에도 나온다.

`waiting`의 `restored`가 `true`면 [백업에서 되살린](#백업에서-되살리면) 작업이라, 이미 연 PR이 있는지 확인하기를 기다린다.

접수와 취소, 다시 맡기기는 이렇게 답한다.

- 접수하면 201과 `QUEUED` 작업을 돌려준다. 같은 저장소, 이슈, `scope`에 진행 중인 작업(`QUEUED`, `RUNNING`, `ASKED`, `PUSHED`)이 있으면 새로 만들지 않고 200과 그 작업을 돌려준다.
- 진행 중인 작업과 `instruction`이나 `agent`, `after`가 다르면 409다. 새 지시나 새로 고른 에이전트, 순서를 조용히 버리지 않는다.
- 끝난 작업(`PR_OPENED`, `NO_CHANGES`, `FAILED`, `CANCELED`)만 있으면 새 작업을 만든다.
- `cancel`은 작업을 멈춘다. 기다리거나 사람의 답을 기다리는(`ASKED`) 작업은 바로 `CANCELED`가 된다(200). 실행하거나 검증하는 중이면 `cancelRequested`를 `true`로 바꾸고 바로 돌아온다(202). agent와 검증을 멈춘 뒤 `CANCELED`가 되고, 그때까지 쓴 token을 남긴다. 저장소를 받는 중이면 다 받은 뒤에 멈춘다. push를 시작했거나 끝난 작업은 409다. push하는 중에 서버가 멈췄다 켜졌으면 다시 취소할 수 있고, 이때 GitHub에 작업의 branch가 남아 있을 수 있다.
- `retry`는 `FAILED`나 `CANCELED`로 끝난 작업을 다시 `QUEUED`로 돌린다. 새 작업을 만들지 않아 branch와 PR이 하나로 유지되고, 앞의 시도와 쓴 token도 남는다. 기준 branch의 최신 commit(PR을 고치던 작업이면 그때 PR의 마지막 commit)에서 새 시도로 처음부터 실행한다. [검증](#검증)에 실패한 작업이면 고친 것에서 한 번 더 이어서 고친다. 처음부터 다시 시키려면 새 작업으로 맡긴다(PR을 연 작업이면 PR에 `/ade`로 시작하는 댓글을 쓴다). 다만 검증을 실행하지 못했거나, GitHub에 닿지 않아 push하지 못했거나, agent가 끝난 뒤에 취소했으면, agent를 다시 실행하지 않고 작업 공간에 남은 결과로 검증부터 한다.
- `POST /api/v1/tasks/<id>/accept`는 [바꿀 것이 없었는지 확인하지 못한](#바꿀-것이-없었으면) 작업을 끝난 것으로 한다. 이미 그렇게 했으면 200과 그 작업을 그대로 돌려준다. 그럴 작업이 아니면 409(`ADE-092`)다.
- `FAILED`나 `CANCELED`가 아닌 작업이나, 같은 저장소, 이슈, `scope`에 다른 작업이 진행 중인 작업을 `retry`하면 409다.
- 본문에 모르는 이름이 있으면 400이다. 이름을 잘못 적은 지시를 조용히 버리지 않는다. 정수 자리에 `2.5`처럼 소수를 적어도 400이다. `retry`와 `cancel`, `accept`는 본문을 읽지 않는다.

#### 이미 맡긴 일과 겹칠 때

같은 이슈에 이미 맡긴 일이 있으면 접수하지 않고 409(`ADE-089`)로 무엇이 있는지 알린다. 같은 파일을 고친 PR이 모르는 사이에 둘이 되는 것을 막는다. `detail`에 나온 값을 모두 `acknowledged`에 적어 다시 보내면 접수한다. 값은 작업이나 분석의 id와 지금의 상태(`TASK`, `PULL_REQUEST`, `MERGED`, `ANALYSIS`, `PROPOSALS`)다. 제안 없이 질문만 남긴 분석은 화면에 보여 주기만 하고 막지 않는다. 작업을 맡기면 더 묻지 않는다. 그사이 겹치는 일이 더 생겼거나, 진행 중이던 작업이 PR을 열었거나 분석이 제안을 냈으면 다시 409다.

- 겹치는 것은 끝나지 않은 작업, PR이 열려 있거나 병합된 작업, 하고 있는 분석, 정하지 않은 제안이 있는 분석이다. PR 없이 끝났거나 PR을 닫은 작업은 아니다.
- `scope`가 서로 다르면 겹치지 않는다. 어느 한쪽이 이슈 전체면 겹친다. 이름만 보고 실제로 같은 파일을 고치는지는 보지 않는다. 하고 있는 분석은 이슈 전체로, 제안은 저마다의 범위로 본다.
- `scope`까지 같은 작업이 진행 중이면 새로 만들지 않으므로 묻지 않는다. 위의 규칙대로 그 작업을 돌려주거나 거절한다. `after`에 적은 작업도 묻지 않는다.
- [지시 하나로 끝까지 맡긴](#지시-하나로-끝까지-맡기기) 것이 나눈 이슈를 스스로 맡길 때와, 분석의 제안을 골라 맡길 때는 막지 않는다. 분석의 화면에는 그 이슈에 따로 맡긴 끝나지 않은 일이 보인다.
- `ade.mode=local`에서는 범위가 다른 두 요청이 똑같은 때에 오면 둘 다 접수할 수 있다.

#### 질문에 답하기

작업이 사람에게 물으면 `ASKED`로 멈추고, 답하면 `QUEUED`로 돌아가 이어서 한다. 기다리는 동안 worker도 자원도 쓰지 않아 다른 작업은 계속한다. 언제까지 답해야 한다는 기한은 없다. 서버를 다시 켜도 질문과 답이 남는다.

agent가 묻는 것은 둘이 모두 맞을 때다. 이슈와 저장소의 문서와 코드를 다 보아도 답이 없고, 고르는 것에 따라 사용자가 보는 동작이나 업무 규칙, 되돌리기 어려운 것, 보안이나 돈이나 개인 정보가 달라진다. 이슈의 말이 코드와 맞지 않거나, 맡은 범위를 크게 넘어야 하거나, 사람만 아는 값이 필요할 때도 묻는다. 이름이나 구현하는 방법은 스스로 정하고 PR에 적는다.

질문은 `Q12`처럼 번호를 붙여 그 이슈에, PR을 고치던 중이면 그 PR에 댓글로 단다. `ade.mode=app`이면 그 프로젝트를 쓰는 사람의 이름을 불러(`@이름`) GitHub의 알림이 간다. 설정 파일에 적은 저장소면 댓글을 다는 것이 본인의 token이라 GitHub가 알리지 않는다. **할 일** 화면의 "질문"에서 본다. 같은 곳에 댓글을 써서 답한다.

```
/ade Q12 2
/ade Q12 둘 다 아니고 이렇게 한다
```

- 선택지가 있으면 숫자는 고른 번호다. 그 밖에는 적은 말이 답이다. 여러 줄도 되고 2000자까지다. 없는 번호를 골랐거나 너무 길면 받지 않고 이유를 답한다. GitHub의 알림에 email로 답해도 된다. 뒤에 붙는 받은 글은 뗀다.
- 번호는 `2번`이라고 적어도 된다. "2번이 낫다"처럼 다른 말이 이어지면 글 전체가 답이다. 선택지가 없는 질문이면 숫자도 글이다.
- 거기에 열린 질문이 하나뿐이면 `/ade 2`처럼 숫자만 적어도 된다. 여럿이면 번호를 적으라고 답한다.
- `/ade`로 [맡길 수 있는](#이슈에-댓글로-맡기기) 사람의 답만 받는다. 받은 답과 답한 사람의 GitHub 이름이 남는다. 다른 이슈나 PR에 단 질문에는 답할 수 없다. `/ade Q12 2`처럼 번호뿐이면 일로 맡지도 않고 그렇다고 답한다.
- 프로젝트를 멈춘 사이에 쓴 댓글은 답도 읽지 않는다. 다시 시작한 뒤에 새로 쓰거나 화면에서 답한다.
- PR의 줄에 단 댓글과 review로 쓴 글은 답으로 받지 않는다. 고치라고 시킨 것으로도 보지 않는다.
- 답이 오면 agent를 새로 실행해, 앞에서 고친 파일과 앞의 agent가 남긴 글, 그동안의 질문과 답을 넘긴다. 기다리는 사이에 기준 branch가 앞서갔어도 고치던 것에서 이어 간다. PR을 고치다 물었는데 그사이 PR에 commit이 더해졌으면 그만둔다. 정한 것은 PR 본문에 남는다. PR이 열린 뒤에 생각이 바뀌면 PR에 `/ade`로 시킨다. 앞의 답보다 나중에 시킨 말이 먼저다.
- 이어 하던 agent가 도중에 실패하거나 한도에 걸리거나 서버가 멈추면 다른 작업처럼 처음부터 한다. 질문과 답은 그대로 넘긴다.
- 처음 맡긴 일과 PR을 고치는 일마다 `ade.worker.max-questions`(기본 3)번까지 묻는다. 다 썼는데도 정하지 못했다고 하면 `FAILED`로 끝내고 이유에 그 질문을 적는다. 이슈에 답을 적고 `retry`하면 고치던 것을 이어받고 새로 센다. 답하지 않고 취소한 것도 그렇다. 0이면 묻지 않고 스스로 정한다. 답해도 [작업 하나에 쓰는 돈](#작업-하나에-쓰는-돈)은 새로 세지 않는다.

화면과 API로도 답할 수 있다.

```
curl localhost:8080/inquiries
curl -X POST localhost:8080/inquiries/12/answer -H 'Content-Type: application/json' -d '{"option":2}'
curl -X POST localhost:8080/inquiries/12/answer -H 'Content-Type: application/json' -d '{"text":"둘 다 아니고 이렇게 한다"}'
curl -X POST localhost:8080/inquiries/12/answer -H 'Content-Type: application/json' -d '{"option":2,"text":"일주일만 둔다"}'
```

- `GET /inquiries`는 답을 기다리는 것만 오래된 것부터 준다. 작업의 상세(`GET /tasks/<id>`)의 `inquiries`에는 답한 것도 있다.
- 선택지의 번호(`option`, 1부터)나 글(`text`)을 적는다. 둘 다 적으면 글은 고른 선택지에 덧붙인 조건이다. 답은 선택지의 글 다음 줄에 `덧붙인 말: `을 붙인 것이 되고, 합쳐서 2000자까지다. 댓글로는 조건을 덧붙일 수 없다. 번호 뒤에 말을 더 적으면 그 글 전체가 답이다. 선택지가 없는 질문도 있다. 화면에서는 작업 상세나 `/ui/inquiries/<번호>`에서 답한다.
- 먼저 온 답 하나만 받는다. 같은 답을 다시 보내면 200이고, 다르게 답하면 409(`ADE-079`)다. 댓글로 다르게 답했으면 이미 받은 답을 알려 준다. 작업을 취소했거나 작업이 끝났으면 질문을 거두고, 그 뒤의 답은 409(`ADE-080`)다.
- 오류는 `application/problem+json`이고 종류는 `code`로 구분한다(`ErrorCode`).

`ade.mode=app`이면 프로젝트의 API가 더 있다.

| 요청 | 하는 일 |
| --- | --- |
| `GET /api/v1/projects` | 내 프로젝트와 맡긴 일의 수 |
| `GET /api/v1/projects/<id>/issues?page=1` | 열린 이슈와 거기에 맡긴 일. GitHub에 닿지 않으면 503이고 `Retry-After`에 기다릴 초가 있다 |
| `POST /api/v1/projects/<id>/goals` | [지시 하나로 끝까지 맡긴다](#지시-하나로-끝까지-맡기기). 본문은 `instruction` 하나다 |
| `GET /api/v1/projects/<id>/goals`, `GET /api/v1/projects/<id>/goals/<goal id>` | 지시가 어디까지 왔는지. 아래에 있다 |
| `POST /api/v1/projects/<id>/goals/<goal id>/instructions` | [지시를 바꾸거나 더한다](#도중에-지시를-바꾸기). 본문은 `instruction` 하나다. 이미 끝났으면 409(`ADE-082`), 20번을 넘으면 409(`ADE-093`)다 |
| `POST /api/v1/projects/<id>/goals/<goal id>/cancel` | 지시를 멈춘다. 이미 끝났으면 409(`ADE-082`)다 |
| `POST /api/v1/projects/<id>/tasks` | 작업을 맡긴다. `issueNumber`는 꼭 적고 `scope`, `instruction`, `agent`, `afterTaskId`, `acknowledged`는 적지 않아도 된다. `afterTaskId`는 `POST /tasks`의 `after`처럼 하나나 배열로 적는다 |
| `POST /api/v1/projects/<id>/analyses` | 분석을 맡긴다. `issueNumber`와 `agent`. `agent`는 적지 않아도 된다 |
| `GET /api/v1/projects/<id>/auto-merge` | [스스로 병합하기](#스스로-병합하기)의 규칙. 저장한 적이 없으면 `version`이 0이고 기본값이 있다 |
| `PUT /api/v1/projects/<id>/auto-merge` | 규칙을 저장한다. `expectedVersion`, `enabled`, `reviewer`(적지 않고 켜면 저절로 정한다), `mergeMethod`(`MERGE`나 `SQUASH`), `maxFiles`, `maxLines`, `protectedPaths`. 그사이 바뀌었으면 409다 |
| `POST /api/v1/projects/<id>/auto-merge/off` | 바로 끈다 |
| `GET /api/v1/projects/<id>/auto-merge/results` | 켜 둔 동안 살펴본 PR 가운데 병합된 수(`merged`), 스스로 병합한 수(`mergedByServer`), 그 뒤 CI가 통과, 실패, 알 수 없음인 수(`passedAfterMerge`, `failedAfterMerge`, `unknownAfterMerge`)와 넘긴 PR(`held`), 스스로 병합한 PR(`recent`) |

- 맡기는 요청에는 `Idempotency-Key` header가 꼭 있어야 한다. 없으면 400이다. 같은 key와 같은 내용으로 다시 보내면 새로 접수하지 않고 200과 앞의 결과를 돌려준다. 같은 key에 다른 내용이면 409다. `acknowledged`는 내용으로 보지 않는다. key는 프로젝트마다, 작업과 분석마다 따로 본다.
- 새로 접수하면 201과 `id`, `status`, 화면의 주소(`link`)를 준다. 진행 중인 작업이 있을 때와 [이미 맡긴 일과 겹칠 때](#이미-맡긴-일과-겹칠-때)의 규칙은 위의 `/tasks`와 같다.
- 지시의 `status`는 `ACTIVE`(하는 중), `ASKING`(답을 기다린다), `LIMITED`(상한에 닿아 답을 기다린다), `DONE`, `STOPPED`다. 나아가지 못하는 이유는 `note`, 답할 것은 `questions` 가운데 `OPEN`인 것이다. 나눈 이슈마다 `state`와 PR이 있고, `results`에는 병합한 수와 사람이 끼어든 횟수(`answers`, `mergedByPerson`, `requests`)가 있다. `merges`가 `false`면 자동 병합이 꺼져 있어 사람이 병합해야 나아간다.
- 일을 맡지 않는 상태의 프로젝트면 409다. 다른 사람의 프로젝트는 없는 것과 똑같이 404다.

조회하면 작업에 연 PR의 지금 상태(`pullRequest`. 병합한 뒤의 CI는 `afterMergeStatus`와 `afterMergeRecovered`이고, `null`이면 확인하지 않은 것이다), [PR을 고친 일](#pr을-연-뒤에-고치기)(`fixes`)과 `attempts`가 붙는다. 시도마다 실행한 agent와 모델, 마지막 응답, 쓴 token과 한도, 검증의 결과가 있다.

에이전트가 일하는 동안에는 `activity`에 마지막으로 한 일이 있다. `kind`는 `READ`, `EDIT`, `WRITE`, `SEARCH`, `COMMAND`, `OTHER` 가운데 하나이고, `target`은 파일의 경로나 명령(`OTHER`면 도구의 이름), `at`은 그 일을 시작한 때, `count`는 이 시도에서 지금까지 한 일의 수다. 몇 초 늦을 수 있다. 에이전트가 돌고 있지 않거나 아직 한 일이 없으면 `null`이다.

```json
"usage": {
  "complete": true,
  "models": [{"model": "…", "inputTokens": 200, "outputTokens": 40, "cacheReadTokens": 60, "cacheWriteTokens": 14, "estimatedCostUsd": 0.0125}]
},
"quotas": [{"window": "five_hour", "firstUtilization": 0.41, "lastUtilization": 0.43, "status": "allowed", "resetsAt": "2026-01-01T05:00:00Z"}],
"checks": [{"directory": "auth", "command": "./gradlew unitTest"}],
"verification": {
  "verifiedAt": "2026-01-01T00:02:00Z", "changedFiles": 3, "skip": null,
  "checks": [{"directory": "auth", "command": "./gradlew unitTest", "outcome": "PASSED", "reason": null}]
}
```

- `estimatedCostUsd`는 가격표로 계산한 추정이다. 구독으로 실행하면 실제 청구액이 아니다.
- `complete`가 `false`면 실행이 도중에 끊겼거나 값이 빠져 일부만 셌다. 실제로는 더 썼을 수 있다.
- 실행 중이거나, 실행하기 전에 실패했거나, 실행 중에 서버가 멈춘 시도는 `usage`가 `null`이다.
- `checks`는 통과한 검증이다. 하나라도 통과하지 못했거나 실행하지 못했으면 비어 있다.
- `verification`에는 실행하려던 검증이 모두 있다. `outcome`은 `PASSED`, `FAILED`, `SKIPPED`(그 폴더가 지워졌다), `NOT_RUN`(앞의 것이 실패했거나 실행하지 못했다)이다. 하나도 실행하지 않았으면 `skip`이 `NONE_CONFIGURED`(설정에 없다), `NO_MATCH`(바뀐 파일에 맞는 것이 없다), `NO_CHANGES`(바뀐 파일이 없다)다. 아직 검증하지 않았거나 이 기록을 남기기 전의 시도면 `verification`이 `null`이다.
- `quotas`는 구독으로 실행할 때 나온다. 이번 실행에서 처음과 마지막에 읽은 사용률이고, 1이면 다 쓴 것이다. 읽지 못한 값은 `null`이다.

## 분석

이슈 하나를 모델이 읽고 작업으로 나눈 제안을 낸다. 코드를 고치거나 작업을 만들지 않는다. 실행기가 `SPRING_AI`인 [에이전트](#에이전트)가 맡는다.

```
curl -X POST localhost:8080/analyses -H 'Content-Type: application/json' \
  -d '{"repo":"owner/name","issue":12,"agent":"issue-analyst"}'
curl localhost:8080/analyses/<id>
```

이슈의 [댓글로도](#댓글로-분석하기) 시작할 수 있다.

- 접수하면 201과 `QUEUED` 분석을 돌려준다. 같은 이슈의 분석이 진행 중(`QUEUED`, `RUNNING`)이면 새로 만들지 않고 200과 그 분석을 돌려준다. 그 분석의 에이전트가 다르면 409다.
- 작업과 다른 thread에서 하나씩 실행한다. 자원의 자리와 예산은 작업과 함께 나눠 쓴다. 자리나 예산이 없으면 기다린다. 쓴 예산은 저절로 돌아오지 않으므로, 남은 금액이 상한의 1.2배보다 적으면 `budget-usd`를 올려야 실행된다. 지금 쓸 수 없는 이유는 작업과 같이 `waiting`에서 본다. 차례만 기다리면 `null`이다.
- 모델은 저장소의 기준 branch와 같은 저장소의 이슈를 읽기만 한다. 이슈는 저장소에 권한이 있는 사람이 쓴 글만 본다.
- 끝나면 `SUCCEEDED`이고 `summary`와 `proposals`가 있다. 제안마다 `scope`, `instruction`, 묶은 이유(`reason`), 근거로 읽은 파일(`evidenceFiles`), 먼저 병합되어야 하는 제안의 번호(`after`)가 있다. 사람이 먼저 정해야 하는 것이 있으면 `questions`에 있다. 바꿀 것이 없다고 보았으면 `proposals`가 비어 있고 `summary`에 이유가 있다.
- 시간과 금액의 상한은 에이전트에, 모델 호출 수(40번)와 도구 호출 수(150번)의 상한은 설정 `ade.analysis`에 있다. 하나라도 닿으면 `FAILED`이고 `failureReason`에 남는다. 다음 호출이 예약한 금액(상한의 1.2배)을 넘길 수 있으면 미리 멈춘다.
- API가 사용 한도에 걸렸거나(429) 바쁘다고 답하면(5xx, 408) 실패로 끝내지 않고 기다렸다가 같은 요청을 다시 보낸다. API가 기다리라고 한 시간은 지킨다. 기다린 시간은 시간의 상한에 넣지 않고, 분석 하나에서 모두 합쳐 한 시간까지다. 그 안에 다시 부를 수 없으면 `FAILED`다. 기다리는 동안은 `RUNNING`이고 자리와 예약한 금액을 쥐고 있어 뒤의 분석도 기다린다. 취소하면 바로 멈춘다. key를 거절했거나 답 없이 끊긴 것은 다시 보내지 않는다. 답 없이 끊긴 요청은 token을 썼을 수 있다. 마지막으로 답을 받은 지 5분이 지나면 API의 cache가 지워졌다고 보고, 앞의 대화를 새로 보내는 값으로 다시 어림해 예약한 금액을 넘길 수 있으면 멈춘다.
- 분석하는 중에 서버가 멈추면 `INTERRUPTED`로 끝난다. 쓴 양을 알 수 없어 예약한 금액을 모두 예산에서 뺀다. 저절로 다시 실행하지 않으므로 필요하면 새로 맡긴다.
- `POST /analyses/<id>/cancel`로 취소한다. 기다리던 분석은 바로 `CANCELED`가 되고 200이다. 실행 중이면 202로 받아 두고, 이미 보낸 모델 호출의 답을 받은 뒤에 멈춘다. 답을 기다리지 않고 끊으면 쓴 token을 알 수 없기 때문이다. 취소를 받은 뒤에 나온 제안은 저장하지 않는다. 그사이 서버가 멈췄어도 `INTERRUPTED`가 아니라 `CANCELED`로 끝나고, 이때는 예약한 금액을 모두 뺀다. 이미 끝난 분석이면 409다.

결과를 읽고 고르는 것은 [화면](#화면)의 `/ui/analyses`가 쉽다. 아래는 API로 하는 방법이다.

`questions`가 있으면 먼저 답한다. 번호는 `questions`의 `number`다.

```
curl -X POST localhost:8080/analyses/<id>/questions/1/answer -H 'Content-Type: application/json' -d '{"option":1}'
curl -X POST localhost:8080/analyses/<id>/questions/2/answer -H 'Content-Type: application/json' -d '{"text":"둘 다 아니고 이렇게 한다"}'
curl -X POST localhost:8080/analyses/<id>/questions/3/answer -H 'Content-Type: application/json' -d '{"option":2,"text":"관리자는 뺀다"}'
```

- 질문마다 선택지(`options`)와 추천(`recommended`, 1부터 센 번호), 이유(`reason`)가 있다. 선택지의 번호(`option`)나 다른 답(`text`)을 적는다. 둘 다 적으면 `text`는 고른 선택지에 덧붙인 조건이고, 합쳐서 500자까지다. 질문은 3개까지다.
- 답은 그 분석의 제안을 맡길 때마다 지시 뒤에 질문과 함께 붙는다. 답하지 않은 질문이 하나라도 있으면 제안을 맡길 수 없고 409다. 버리는 것은 된다.
- 한번 답하면 바꿀 수 없다. 같은 답을 다시 보내면 200이고, 다르게 답하면 409다. 바꾸려면 제안을 맡길 때 `instruction`에 적거나 새로 분석한다. 고친 `instruction`이 답과 다르면 agent는 `instruction`을 따른다. 질문과 답을 붙인 길이가 4000자를 넘으면 400이다. 화면은 붙는 글과 적을 수 있는 글자 수를 미리 보여 준다.
- 답에 따라 작업이 통째로 달라지면 모델은 제안 없이 질문만 낸다. 이때는 답한 뒤 새로 분석한다. 화면에서는 한 번에 한다(답하고 분석). 같은 이슈의 새 분석은 어떻게 시작했든 앞서 이렇게 묻고 답한 것을 마지막 5번의 분석까지 함께 받고, 정한 것을 다시 묻지 않는다. 이미 한 답을 바꾸려면 이슈에 댓글로 적고 새로 분석한다. 나중에 쓴 댓글을 따른다. 이슈에 답을 쓰고 `/ade 분석`이라고 해도 된다.

제안은 사람이 고른 것만 작업이 된다. 번호는 `proposals`의 `number`다.

```
curl -X POST localhost:8080/analyses/<id>/proposals/1/accept
curl -X POST localhost:8080/analyses/<id>/proposals/2/accept -H 'Content-Type: application/json' \
  -d '{"scope":"login","instruction":"로그인만 고친다","agent":"kotlin-backend"}'
curl -X POST localhost:8080/analyses/<id>/proposals/3/discard
```

- `scope`와 `instruction`은 고칠 때만 적는다. `agent`가 없으면 기본 에이전트가 맡는다. 답과 그 뒤의 일은 `POST /tasks`와 같다.
- 제안에 `after`가 있으면, 그 제안으로 만든 작업의 PR이 병합된 뒤에 시작한다([API](#api)의 `after`와 같다). 그래서 앞의 제안부터 맡긴다. 아직 정하지 않았으면 409다. 앞의 제안을 버렸으면 그것이 기다리려던 제안을 기다리고, 남은 것이 없으면 기다리지 않는다. 화면은 버리기 전에 뒤의 제안이 무엇을 기다리게 되는지 보여 주고 확인을 받는다. API는 바로 버린다. 버려도 뒤의 제안이 저절로 시작하지는 않는다. 앞의 제안을 다른 작업으로 다시 맡겼으면, 맡길 때 `after`에 그 작업의 id를 적어 그것을 기다리게 한다. 제안에는 앞의 제안이 하나뿐이지만, 맡길 때는 `after`에 작업을 여럿 적어도 된다.
- 제안마다 `decision`에 그대로 맡겼는지(`ACCEPTED`), `scope`나 `instruction`을 고쳐서 맡겼는지(`EDITED`), 버렸는지(`DISCARDED`)가 남고, `taskId`에 만들어진 작업이 남는다. 한번 정하면 바꿀 수 없다.
- 같은 제안을 같은 내용으로 다시 맡기면 작업을 새로 만들지 않고 200과 그 작업을 돌려준다. 작업이 끝났거나 그 뒤에 설정이 바뀌었어도 같다. `agent`와 `after`는 적었을 때만 비교한다. 이미 버렸거나 다른 내용으로 맡겼으면 409다.

### 댓글로 분석하기

등록한 저장소의 이슈에 이렇게 댓글을 쓰면 API를 부르지 않고 분석을 시작한다. 덧붙일 말은 다음 줄부터 적는다.

```
/ade 분석
로그인 화면은 다른 이슈에서 하므로 뺀다
```

- 설정 `ade.default-analyst`에 적은 에이전트가 분석한다. 실행기가 `SPRING_AI`여야 한다. 적지 않았거나 등록하지 않았으면 맡지 않고 그렇게 답한다.
- 첫 줄이 정확히 `/ade 분석`일 때만이다. `/ade 분석 화면의 글자를 고친다`처럼 같은 줄에 말이 이어지면 [작업](#이슈에-댓글로-맡기기)이 된다.
- 끝나면 요약, 먼저 정할 것, 제안을 이슈에 댓글로 단다. 실패했으면 그 이유를, 취소했으면 취소했다고 단다. API로 시작한 분석에는 달지 않는다.
- 질문에 답하고 제안을 맡기는 것은 화면이나 API로 한다. 댓글로는 하지 않는다. 다만 제안 없이 질문만 냈으면 이슈에 답을 쓰고 새로 분석해도 된다.
- 이 이슈의 분석이 진행 중이면 새로 시작하지 않고 그 결과를 단다. 그 분석이 시작된 뒤에 쓴 말은 읽지 않았을 수 있다. 그 분석의 에이전트가 다르면 맡지 않고 그렇게 답한다.
- 누구의 댓글을 보는지, 언제 읽는지는 작업을 맡길 때와 같다.

### 평가

`GET /analyses/summary`는 끝난 분석을 에이전트의 버전마다 모은다. 끝난 모양마다의 분석 수, 사람이 그대로 맡기고 고치고 버린 제안의 수, token과 추정 비용, 평균 비용과 시간이 있다. `role`이나 `model`을 바꿔 다시 등록하면 버전이 올라가므로 전과 비교할 수 있다. `unknownUsage`가 0이 아니면 쓴 양을 다 알지 못하는 분석이 있어 비용이 실제보다 적을 수 있다.

실제 모델로 평가하는 순서다. Claude를 API key로 부르므로 돈이 든다.

1. 설정에 `anthropic-api-key` [자원](#자원)을 적는다. `budget-usd`가 전체의 상한이다. 분석마다 에이전트의 `budgetUsd`의 1.2배를 예약하므로, 1달러짜리 에이전트로 이슈 10개를 맡기면 분석의 추정 비용은 많아도 12달러쯤이다. 맡긴 제안을 작업으로 실행하는 비용은 따로다.
2. 대상 저장소를 `ade.repositories`에 적고, 이슈와 코드를 읽을 수 있는 `ade.github.token`을 적는다. 작업까지 돌리려면 코드와 PR의 쓰기 권한도 있어야 한다. `ade.worker.enabled`를 켜고 서버를 띄운다. 분석만 할 때도 worker를 켜려면 [agent의 image와 proxy](#agent를-실행할-환경)가 있어야 한다.
3. `issue-analyst`를 [등록](#에이전트)하고 이슈를 맡긴다. 하나씩 실행한다. 처음에는 하나만 맡겨 `SUCCEEDED`가 되는지와 비용을 본다.
   ```
   for issue in 12 15 18; do
     curl -X POST localhost:8080/analyses -H 'Content-Type: application/json' \
       -d "{\"repo\":\"owner/name\",\"issue\":$issue,\"agent\":\"issue-analyst\"}"
   done
   ```
4. 제안을 맡기려면 실행기가 `CLAUDE_CLI`인 에이전트도 하나 등록하고, `ade.default-agent`나 맡길 때의 `agent`에 적는다. 자원은 1번의 것을 써도 된다.
5. 제안마다 맡기거나 고치거나 버린다. 맡긴 제안은 바로 작업으로 실행된다. 작업까지 돌리지 않으려면 맡긴 분석이 모두 끝나면 `ade.worker.enabled`를 끄고 다시 띄워서 고르고, 만들어진 작업은 `POST /tasks/<id>/cancel`로 취소한다. 제안에 남은 결정은 그대로다.
6. `GET /analyses/summary`를 읽는다. 실제 청구액은 API key를 만든 곳에서 확인한다.

## 지표

`GET /actuator/prometheus`로 [Prometheus](https://prometheus.io/docs/introduction/overview/)가 읽는 형식의 숫자를 내보낸다. 모으고 그리는 서버는 이 저장소에 없다. 다른 요청처럼 이 컴퓨터에서 `localhost`나 `127.0.0.1`로 온 것만 받는다. container에서 `host.docker.internal`로 부르면 403이다([화면](#화면)).

| 이름 | label | 뜻 |
| --- | --- | --- |
| `ade_queue_size` | `kind` | 기다리는 작업(`task`)과 분석(`analysis`)의 수 |
| `ade_queue_longest_wait_seconds` | `kind` | 가장 오래 기다린 것이 기다린 시간. 작업이 다시 기다리게 되면 그때부터 잰다. |
| `ade_queue_wait_seconds` | `kind` | 꺼낼 때까지 기다린 시간의 분포 |
| `ade_queue_search_seconds` | `found` | worker가 실행할 작업을 한 번 찾는 데 걸린 시간. 찾지 못했으면 `found`가 `false`다. |
| `ade_running` | `kind` | 실행 중인 작업과 분석의 수 |
| `ade_tasks_blocked` | | 앞의 작업이 병합되기를 기다리는 작업의 수. `ade_queue_size`에는 들지 않고, 기다린 시간은 앞의 작업이 끝난 때부터 잰다. |
| `ade_tasks_pushed` | | push했고 PR은 아직 없는 작업의 수. 계속 0이 아니면 GitHub에 닿지 않는 것이다. |
| `ade_runs_seconds` | `kind`, `resource`, `outcome` | 끝난 시도와 분석이 걸린 시간과 결과. 시도는 작업 공간의 준비까지 잰다. 끊긴 것과 시작하기 전에 끝난 분석(취소, 바뀐 설정)은 들지 않는다. |
| `ade_tasks_ended_total` | `status`, `cause` | 끝난 작업의 수. `FAILED`면 `cause`에 원인(`FailureCause`)이 있다. 검증에 실패했다가 이어서 고친 것은 들지 않고, 끝내 고치지 못한 것만 `CHECK_FAILED`로 센다. |
| `ade_pull_requests_seconds` | `state`, `helped` | PR이 병합되거나(`MERGED`) 닫힐(`CLOSED`) 때까지 걸린 시간과 수. `helped`는 사람이 commit을 더했는지다. |
| `ade_fixes_total` | `kind`, `result` | PR을 고치는 일이 끝난 수. CI 실패(`CI`)와 댓글로 시킨 것(`REVIEW`)을 나눈다. `FAILED`나 `CANCELED`로 끝난 것은 `ade_tasks_ended_total`에만 있다. |
| `ade_runs_interrupted_total` | `kind` | 지금까지 끊긴 시도와 분석의 수. DB에서 세어 서버를 다시 켜도 이어진다. |
| `ade_startup_recovered` | `result` | 이번에 서버를 켤 때 정리한 끊긴 작업의 수. 다시 기다리게 했거나(`requeued`), `FAILED`나 `CANCELED`로 끝냈다. |
| `ade_tasks_abandoned_total` | `result` | 서버가 도는 중에, 끝을 저장하지 못해 정리한 작업의 수 |
| `ade_tokens_total` | `resource`, `model`, `type` | 쓴 token의 수 |
| `ade_resource_running`, `ade_resource_slots` | `resource` | 자원으로 실행 중인 수와 동시에 실행할 수 있는 수 |
| `ade_resource_budget_usd`, `ade_resource_charged_usd`, `ade_resource_reserved_usd` | `resource` | 예산, 예산에서 뺀 금액, 실행 중인 것이 예약한 금액. API key에만 있다. |
| `ade_resource_utilization` | `resource`, `window` | 마지막으로 읽은 한도의 사용률. 초기화 시각이 지난 것은 나오지 않는다. |

- 기다리는 수와 자원의 상태는 15초마다(`ade.metrics.interval`) DB에서 읽는다. DB에 닿지 않으면 그 값들이 사라진다. 나머지는 일어날 때 세고, 서버를 다시 켜면 0부터 센다.
- 실패의 수는 `increase(ade_tasks_ended_total{status="FAILED"}[1d])`처럼 본다. 서버를 켜면서 `FAILED`로 끝낸 작업은 여기서 빠질 수 있으므로 `ade_startup_recovered`를 함께 본다. `ade_tokens_total`도 서버를 켠 뒤 그 모델을 처음 쓴 한 번은 `increase`에 잡히지 않는다.
- HTTP 요청(`http_server_requests_seconds`), DB 연결(`hikaricp_connections`), JVM의 지표도 함께 나온다.

## 코드 규칙

코드를 고치기 전에 [구조](docs/architecture.md)를 본다. 작업 하나의 흐름, 주요 결정과 이유, 자주 고칠 곳이 적혀 있다.

레이어는 `api`(Presentation), `application`(Business, 기능 하나에 class 하나, 공개 메서드는 `execute`), `domain`(Implement와 값, 예외), `storage`(Data Access)다. 위에서 아래로만, 건너뛰지 않고 참조한다. `LayerRulesTest`가 검사한다. `preflight`는 서버와 따로 도는 점검 프로그램이라 레이어에 들지 않는다. 서버는 이 패키지를 참조하지 않는다.

## 테스트

```
./gradlew test            # container 테스트를 뺀 전부. DB 테스트가 MySQL을 Docker 컨테이너로 띄운다.
./gradlew unitTest        # Docker가 없는 곳에서. DB 테스트(@Tag("db"))도 뺀다.
./gradlew containerTest   # agent의 container를 실제로 띄운다. 위의 image와 proxy를 먼저 준비한다.
./gradlew crashTest -Pkills=100   # 서버를 임의의 순간에 강제로 끝내고 다시 켜기를 되풀이한다. 준비할 것은 containerTest와 같다.
./gradlew faultTest -Pseconds=600 -Pseed=7   # 켜 둔 서버에 DB와 GitHub의 장애를 겹쳐 일으킨다. 준비할 것은 containerTest와 같다.
./gradlew allocationReport   # 자원을 고르는 배분 규칙(AUTOMATIC)을 선착순과 비교한 표를 출력한다. 시간을 빨리 감는 실험이다.
./gradlew loadReport   # 가짜 agent로 부하를 걸어, 쌓인 기록과 기다리는 작업의 수에 따라 얼마나 느려지는지 표로 출력한다. 5분쯤 걸린다.
```

`bash demo/test.sh`는 켜 둔 [체험](#체험하기)에서 이슈부터 병합까지와 강제 종료, 사용 한도, 검증 실패를 사람 대신 해 본다. CI에서도 돌린다.

token을 쓰는 테스트는 없다. `crashTest`는 서버를 별도의 process로 띄우고 `SIGKILL`로 끝내며, 작업마다 PR이 하나 열리고, CI 실패와 시킨 댓글마다 commit이 하나만 더해지고, 답이 하나만 달리고, 사람의 commit이 그대로 있고, 남는 container와 작업 공간이 없고, 끊긴 분석이 모두 끝나는지 본다. CI에서는 10번만 끝낸다. Ctrl+C와 `SIGTERM`으로 멈췄을 때 작업이 실패로 끝나지 않는지, 백업에서 되살렸을 때 같은 일을 두 번 하지 않는지도 본다. `faultTest`는 서버를 켜 둔 채로 DB와 GitHub를 끊거나, 늦추거나, 답을 잃게 하고, 가끔 서버도 끝낸다. 장애 때문에 실패한 작업이 없고, 끝난 agent를 다시 실행하지 않고, 앞의 작업이 끝나기 전에 시작한 작업이 없고, 위의 것들도 그대로인지 본다. 지시를 저장소마다 하나씩 맡기고, 한 프로젝트에 여럿 맡기고, 금액 상한을 작게 두고도 돌린다. `seed`는 장애의 순서만 정한다. 겹치는 때는 실행마다 다르다. `EndToEndTest`가 접수부터 PR까지를 가짜 `claude`와 `codex`, 가짜 GitHub로 확인한다. agent를 실행하는 코드는 가짜 CLI(`src/test/resources/fake-claude/claude`, `fake-codex/codex`)로, 실제 Claude Code와 Codex가 주고받는 형식은 가짜 모델 API(`FakeApi.java`)에 연결해 `containerTest`에서 확인한다. Claude Code나 Codex의 버전을 올리면 이 테스트부터 돌린다.
