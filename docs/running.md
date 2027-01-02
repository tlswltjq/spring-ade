# 처음 켜는 순서

내 컴퓨터에서 서버를 켜고, 내 구독으로 첫 작업을 맡겨 PR을 받기까지의 순서다. 설정마다의 뜻은 [사용 설명서](guide.md)에 있다.

필요한 것은 Claude나 ChatGPT의 유료 구독, 또는 API key(Anthropic이나 OpenAI), 작업을 맡길 GitHub 저장소, memory 16GB 정도의 컴퓨터다. 디스크는 10GB 이상 비워 둔다.

> 지금까지 Linux에서만 실행했다. Windows와 macOS의 Docker Desktop에서는 아직 실행해 보지 않았다. 다르게 동작하면 4번의 `preflight`가 알려 준다. Docker 항목에서 실패하면 작업을 맡기지 않는다.

## 1. 컴퓨터 준비

### Windows

WSL2의 Ubuntu 안에서 실행한다. PowerShell에서 바로 실행하는 것은 확인하지 않았다.

1. PowerShell을 관리자로 열어 `wsl --install -d Ubuntu-24.04`를 실행하고, 컴퓨터를 다시 켠다. 이미 WSL을 쓰면 `wsl --update`를 먼저 실행한다.
2. 시작 메뉴에서 Ubuntu를 열어 Linux의 사용자 이름과 비밀번호를 만든다. PowerShell의 `wsl -l -v`에서 Ubuntu-24.04의 VERSION이 2인지 본다. 1이면 `wsl --set-version Ubuntu-24.04 2`를 실행한다.
3. [Docker Desktop](https://docs.docker.com/desktop/setup/install/windows-install/)을 설치하고 켠다. Settings > Resources > WSL integration에서 Ubuntu-24.04를 켠다. Ubuntu 안에 Docker를 따로 설치하지 않는다.
4. 열려 있던 Ubuntu 창을 닫고 새로 열어 아래를 실행한다. 이제부터 나오는 명령은 모두 이 창에서 실행한다.

```
sudo apt update && sudo apt install -y openjdk-21-jdk-headless git curl
docker version   # Server가 28 이상이면 된다
```

저장소는 반드시 Ubuntu의 홈 폴더(`~`)에 받는다. `/mnt/c` 아래는 느리고, 파일의 권한이 달라 실패할 수 있다. Windows에서 받아 둔 폴더를 옮겨 쓰지 말고 새로 받는다.

WSL은 컴퓨터 memory의 절반을 쓴다. `preflight`가 모자란다고 하면 Windows의 `%UserProfile%\.wslconfig`에 아래처럼 적고 PowerShell에서 `wsl --shutdown`을 한 뒤 Docker Desktop과 Ubuntu를 다시 켠다.

```
[wsl2]
memory=10GB
```

### Linux

[Docker Engine](https://docs.docker.com/engine/install/) 28 이상, JDK 21, git을 설치한다. `sudo` 없이 `docker version`이 되어야 한다.

켜 둘 서버(Ubuntu 24.04나 20.04)가 따로 있으면 아래의 순서 대신 [서버에 설치해 두기](#서버에-설치해-두기)를 따른다.

### macOS

Docker Desktop, JDK 21, git을 설치한다. Docker Desktop의 Settings > Resources에서 memory를 8GB 이상으로 둔다.

## 2. 저장소를 받고 DB와 proxy를 띄운다

```
cd ~ && git clone https://github.com/tlswltjq/spring-ade.git && cd spring-ade
docker compose -f docker/compose.yml build agent proxy
docker compose -f docker/compose.yml up -d --wait
cp ade-local.example.yml ade-local.yml && chmod 600 ade-local.yml
```

설정은 `nano ade-local.yml`로 고친다. `Ctrl+O`, `Enter`로 저장하고 `Ctrl+X`로 닫는다.

## 3. token 두 개를 만들어 `ade-local.yml`에 적는다

**Claude 구독**

```
docker run --rm -it ade-agent claude setup-token
```

나온 주소를 browser에서 열어 로그인한다. browser에 코드가 나오면 terminal에 붙여 넣는다. 그러면 terminal에 `sk-ant-oat`로 시작하는 token이 나온다. 1년 동안 쓸 수 있고, 어디에도 저장되지 않으므로 바로 옮겨 적는다. `ade.resources`의 `credential`에 적는다. 창이 좁으면 token이 두 줄로 나오는데, 줄바꿈 없이 한 줄로 적는다.

구독 대신 API key를 쓰려면 예시에서 막아 둔 `anthropic-api-key`를 풀고 `claude-subscription`을 지운다. key는 [Claude Console](https://platform.claude.com/settings/keys)에서 만든다. 쓴 만큼 돈이 나간다. `budget-usd`는 이 자원에 쓸 수 있는 돈이고, 에이전트의 `budgetUsd`(한 번 실행에 쓸 돈, 기본 5)의 1.2배보다 작으면 에이전트를 등록할 수 없다. 작게 시작하려면 `budget-usd`를 3으로 적고, 5번에서 `"budgetUsd": 1`을 함께 보낸다.

Codex로 실행하려면 ChatGPT 구독으로 [서버에서 로그인](guide.md#chatgpt-구독으로-codex-실행하기)하거나, [OpenAI의 API key](https://platform.openai.com/api-keys)를 `type: openai-api-key`로 적는다. 자원의 모양은 [자원](guide.md#자원)에 있다.

**GitHub**

[새 fine-grained token](https://github.com/settings/personal-access-tokens/new)을 만든다.

- Resource owner: 저장소의 주인을 고른다. 조직의 저장소면 조직의 관리자가 승인해야 쓸 수 있을 때가 있다
- Expiration: 끝나는 날을 정한다. 지나면 새로 만들어 바꿔 적는다
- Repository access: Only select repositories에서 작업을 맡길 저장소만 고른다
- Repository permissions: Actions는 Read-only, Issues와 Contents와 Pull requests는 Read and write
- 저절로 붙는 Metadata 말고는 다른 권한을 주지 않는다

나온 token을 `ade.github.token`에, 저장소의 이름을 `ade.repositories`의 `name`에 적는다. `base-branch`와 `checks`는 그 저장소에 맞게 고친다. Java 21이 아닌 것을 쓰면 `setup`과 `allowed-hosts`도 적는다([실행 환경](guide.md#실행-환경)). DB가 필요한 테스트는 Testcontainers로 `mysql:8.4`를 띄우는 것만 `checks`에서 돈다([검증](guide.md#검증)).

## 4. 점검한다

```
./gradlew preflight
```

실패한 것을 고치는 방법이 함께 나온다. "준비됐습니다"가 나올 때까지 고치고 다시 실행한다. 여기까지는 돈도 구독의 한도도 쓰지 않는다.

구독의 token은 모양만 본다. 실제로 되는지는 한 번 물어봐서 확인한다. 한도를 아주 조금 쓴다. 첫 줄을 실행하고 token을 붙여 넣으면 화면에는 보이지 않는다.

```
read -rs CLAUDE_CODE_OAUTH_TOKEN && export CLAUDE_CODE_OAUTH_TOKEN
docker run --rm -e CLAUDE_CODE_OAUTH_TOKEN ade-agent claude -p "OK라고만 답해"
unset CLAUDE_CODE_OAUTH_TOKEN
```

`OK`가 나오면 된다. 로그인하라는 말이나 `401`이 나오면 3번으로 돌아가 token을 다시 만든다.

## 5. 서버를 켜고 에이전트를 등록한다

```
./gradlew bootRun
```

`Started AdeApplicationKt`가 나오면 켜졌다. 이 창은 그대로 두고, 새 창에서 에이전트를 등록한다. 이름은 `ade-local.yml`의 `default-agent`와 같아야 한다. 한 번만 하면 된다.

```
curl -X PUT localhost:8080/agents/kotlin-backend -H 'Content-Type: application/json' -d '{
  "model": "claude-sonnet-5-6",
  "timeLimitMinutes": 30
}'
```

구독이나 API key는 `ade-local.yml`에 적은 것을 서버가 [실행기에 맞게](guide.md#자원) 쓴다. Codex를 쓰면 `"executor": "CODEX_CLI"`를 더하고, `model`을 `gpt-6.2-sol`처럼 OpenAI의 것으로 적는다. 이미 Claude로 등록한 이름은 Codex로 바꿀 수 없으므로 다른 이름으로 등록하고, `default-agent`도 그 이름으로 고친다. 역할과 허용할 명령은 [에이전트](guide.md#에이전트)를 보고 정한다. 이슈를 작업으로 나누는 [분석](guide.md#분석)과 그 [평가](guide.md#평가)는 Anthropic의 API key가 있어야 한다.

## 6. 첫 작업을 맡긴다

작고, 할 일이 분명하고, 내가 쓴 이슈를 고른다. 다른 사람이 쓴 이슈는 그 사람이 저장소의 구성원이나 협업자일 때만 맡길 수 있다.

> PR이 열리면 AI가 쓴 코드가 그 저장소의 CI에서 실행된다. CI가 내 서버(self-hosted runner)에서 돈다면 container 밖의 그 서버에서 실행된다. 괜찮은지 먼저 정한다.

```
curl -X POST localhost:8080/tasks -H 'Content-Type: application/json' -d '{"repo":"owner/name","issue":12}'
```

이슈에 `/ade`라고 댓글을 써도 된다([이슈에 댓글로 맡기기](guide.md#이슈에-댓글로-맡기기)).

응답에 `tsk_`로 시작하는 `id`가 있다. 아래의 `tsk_...`에 그 값을 넣어 상태를 본다.

```
curl localhost:8080/tasks/tsk_...
```

- `QUEUED`, `RUNNING`, `PUSHED`를 거쳐 `PR_OPENED`가 되면 `prUrl`에 PR의 주소가 있다. 바꿀 것이 없었으면 `NO_CHANGES`이고, 서버가 무엇을 확인했는지 `noChange`에 있다([바꿀 것이 없었으면](guide.md#바꿀-것이-없었으면)).
- PR의 CI(GitHub Actions)가 실패하면 서버가 같은 PR에서 두 번까지 고친다. 바꾸고 싶은 것이 있으면 PR에 `/ade 이름을 줄여 줘`처럼 댓글로 시킨다. 그동안 작업은 다시 `QUEUED`, `RUNNING`이 된다([PR을 연 뒤에 고치기](guide.md#pr을-연-뒤에-고치기)).
- `QUEUED`에서 멈춰 있으면 `waiting`에 이유가 있다. `after`에 작업이 있으면 그 작업들의 PR을 모두 병합해야 시작한다.
- `FAILED`면 `failureReason`을 보고 고친 뒤 `curl -X POST localhost:8080/tasks/tsk_.../retry`로 다시 맡긴다. agent가 쓰지 못한 명령은 서버의 로그에 남는다.
- 멈추려면 `curl -X POST localhost:8080/tasks/tsk_.../cancel`이다.
- 쓴 token은 `attempts`의 `usage`에, 구독의 남은 한도는 `curl localhost:8080/resources`에 있다.

첫 작업에서는 대상 저장소의 의존성을 처음부터 받아 오래 걸린다. agent와 검증은 받은 것을 나눠 쓰지 않아서, 첫 검증도 다시 받는다. 다음부터는 각자 받아 둔 것을 쓴다. 첫 검증이 시간 상한에 걸리면 그 폴더의 `time-limit`을 늘린다.

## 7. 끄고 다시 켠다

- 서버는 `Ctrl+C`로 끈다. 실행하던 작업은 다시 켤 때 이어 간다. agent를 실행하는 중이었으면 처음부터 다시 하므로, 되도록 `curl localhost:8080/resources`의 `running`이 0일 때 끈다. 같은 작업의 agent가 도는 중에 연달아 세 번 끊기면 그 작업은 `FAILED`가 된다.
- 컴퓨터를 다시 켜면 Docker를 켜고 `./gradlew bootRun`만 하면 된다. MySQL과 proxy는 Docker와 함께 뜬다. 컴퓨터가 절전에 들어가면 작업도 멈춘다.
- 새 버전으로 올릴 때는 서버를 끄고 아래를 실행한다. 작업의 기록은 남는다.

```
git pull
docker compose -f docker/compose.yml build agent proxy
docker compose -f docker/compose.yml up -d --wait
docker compose -f docker/compose.yml restart proxy   # 허용한 주소의 목록을 다시 읽는다
./gradlew preflight && ./gradlew bootRun
```

- 지우려면 서버를 끄고 받은 저장소의 폴더에서 아래를 실행한다. 그 뒤에 폴더도 지운다. 작업의 기록, 아직 push하지 않은 결과, token을 적은 설정이 모두 사라진다. GitHub과 Claude의 token, API key는 각 사이트에서 폐기한다.

```
docker ps -aq -f label=ade.proxy | xargs -r docker rm -f        # 저장소마다 띄운 proxy
docker network ls -q -f label=ade.proxy | xargs -r docker network rm
docker compose -f docker/compose.yml down -v
docker volume rm $(docker volume ls -q -f name=^ade-gradle)
docker images -q ade-setup | xargs -r docker image rm            # 저장소마다 설치한 것
docker image rm ade-agent ade-proxy
rm -rf ~/.ade ade-local.yml
```

## GitHub App으로 켜기

다른 기기의 browser에서도 쓰려면 GitHub로 로그인하는 서버(`ade.mode: app`)로 켠다. 정한 운영자 한 사람만 들어올 수 있다. 위의 순서와 다른 것만 적는다.

1. 이 서버를 여는 HTTPS 주소를 정한다. 서버는 전처럼 `127.0.0.1:8080`에서만 듣고, HTTPS는 같은 컴퓨터의 proxy가 맡는다. 예를 들어 [Tailscale](https://tailscale.com/kb/1312/serve)이면 `tailscale serve --bg 8080`을 실행하고 나온 주소다. nginx처럼 `Host`를 바꿔 넘기는 proxy면 받은 그대로 넘기게 한다(`proxy_set_header Host $http_host;`). 다르면 모든 요청이 403(`ADE-053`)이다.
2. GitHub App을 만든다. 아래 주소의 `<주소>` 세 곳을 1번의 것으로 바꿔 browser로 열면 이름만 빼고 채워져 있다. 이름은 GitHub 전체에서 겹치지 않게 정한다. 채워진 것이 아래와 같은지 보고 만든다.
   ```
   https://github.com/settings/apps/new?url=https://<주소>&callback_urls[]=https://<주소>/login/oauth2/code/github&setup_url=https://<주소>/ui/installations/callback&public=false&webhook_active=false&contents=write&issues=write&pull_requests=write&actions=read
   ```
   - Homepage URL: 1번의 주소
   - Callback URL: `https://<주소>/login/oauth2/code/github`
   - Expire user authorization tokens는 켜 두고, Request user authorization (OAuth) during installation은 끈다. 켜면 설치한 뒤에 Setup URL로 돌아오지 않는다
   - Setup URL: `https://<주소>/ui/installations/callback`. Redirect on update는 끈다
   - Webhook의 Active를 끈다. 설치가 바뀐 것은 서버가 5분마다 읽어 안다. GitHub가 서버에 닿으면 켜도 된다. 그때 Webhook URL은 `https://<주소>/webhooks/github`이고, 정한 secret을 `webhook-secret`에 적는다
   - Repository permissions: Contents, Issues, Pull requests는 Read and write, Actions는 Read-only. Metadata는 저절로 Read-only다. 나머지는 주지 않는다. 하나라도 모자라면 저장소를 쓰지 못한다
   - Where can this GitHub App be installed?는 Only on this account
3. App의 화면에서 App ID와 Client ID를 보고, client secret을 만들고, private key를 만들어 받는다. App의 주소(`github.com/apps/<slug>`)에 나오는 이름과 내 숫자 id(`gh api user --jq .id`)도 본다. private key 파일은 서버에 두고 서버를 실행하는 사용자만 읽게 한다(`chmod 600`).
4. `ade-local.yml`에 `mode: app`과 `app`의 `base-url`, `id`, `slug`, `client-id`, `client-secret`, `private-key-path`, `operator-id`를 적는다. `repositories`와 `github.token`은 지운다. `./gradlew preflight`가 빠진 것과 모자란 권한을 알려 준다. 빠졌거나 틀린 채로 켜면 서버가 뜨지 않는다.
5. 서버를 켜고 1번의 주소를 열어 로그인한다. 로그인은 서버의 memory에만 있어, 서버를 다시 켜면 다시 로그인한다.
6. 화면에서 차례로 한다. 에이전트는 서버가 켜지면서 [등록해 둔다](guide.md#기본-에이전트). **프로젝트**의 "저장소 가져오기"에서 App을 설치하고 저장소 하나를 고른다. 서버가 저장소를 읽어 채운 설정을 보고 "시작"을 누른다. 검증이 한 번 통과하면 저절로 일을 맡을 수 있게 된다. 그다음 **이슈**에서 "작업 시작"을 누른다. 처음에는 작은 이슈 하나로 해 본다.

이 컴퓨터에서만 써 보려면 `base-url`을 `http://localhost:8080`으로 적고 그 주소로 연다. `127.0.0.1`로는 열리지 않는다. `curl`로 부르는 API와 `sudo ade ui`도 로그인하지 않아 되지 않는다. 작업 대기열은 로그인 없이 `sudo ade queue`로, 사람을 기다리는 할 일은 `sudo ade inbox`로 조회합니다.

## 서버에 설치해 두기

늘 켜 두는 Ubuntu 24.04나 20.04 서버(x86이나 ARM)면 위의 1~7번을 두 명령으로 한다. OCI에 서버부터 만들려면 [browser만으로 OCI에 켜기](oci.md)를 따른다. memory 12GB, 디스크 50GB를 기준으로 삼았다.

```
curl -fsSL https://raw.githubusercontent.com/tlswltjq/spring-ade/main/deploy/install.sh | sudo bash
sudo ade setup
```

- 첫 줄은 Docker, JDK, agent의 image, DB와 proxy, 서버를 준비한다. 10분쯤 걸린다. 끊기면 다시 실행한다. 이미 있는 Docker는 28 이상이면 그대로 쓴다. Ubuntu 20.04는 package의 Docker가 26이라, [Docker의 안내](https://docs.docker.com/engine/install/ubuntu/)대로 28 이상을 먼저 설치한다. 새로 만드는 서버는 지원이 끝나지 않은 24.04로 한다.
- 둘째 줄은 저장소와 그 저장소가 쓰는 언어, token 두 개를 묻고, 점검하고, 서버를 켜고, 에이전트를 등록한다. token을 만드는 방법은 [3번](#3-token-두-개를-만들어-ade-localyml에-적는다)과 같고, 물을 때 주소와 권한을 알려 준다. Claude 구독만 묻는다. API key만 있으면 `setup` 대신 예시를 복사해(`sudo install -m 600 -o ade -g ade /home/ade/spring-ade/ade-local.example.yml /home/ade/spring-ade/ade-local.yml`) `sudo ade edit`로 채우고, `sudo ade check`, `sudo ade start`를 한 뒤 [5번](#5-서버를-켜고-에이전트를-등록한다)의 `curl`로 에이전트를 등록한다.
- 서버를 다시 켜면 ADE도 켜진다. 사용자 `ade`로 돌고, 설정은 `/home/ade/spring-ade/ade-local.yml`에 있다.
- ADE는 서버 안에서만 접속된다. 로그인이 없으므로 8080을 밖에 열거나 reverse proxy를 붙이지 않는다. 일을 맡기고 결과를 보는 것은 GitHub에서 하고, 화면은 서버 안에서 `sudo ade ui`로 본다.

나머지도 `ade` 명령으로 한다. `ade`만 치면 목록이 나온다.

| 할 일 | 명령 |
| --- | --- |
| 버전, 상태, 자원의 한도 | `sudo ade status` |
| 대기 중이거나 실행 중인 작업 | `sudo ade queue`. 화면의 [작업 대기열과 실행 현황](guide.md#화면)과 같은 내용을 로그인 없이 조회합니다. 로그인이 있는 서버(`ade.mode=app`)에서만 지원합니다 |
| 사람의 답이나 확인을 기다리는 할 일 | `sudo ade inbox`. 화면의 [할 일](guide.md#화면)과 같은 내용(답할 질문, 검토할 제안과 PR, 실패한 작업, 멈춘 프로젝트)을 로그인 없이 조회합니다. 조회만 합니다. 로그인이 있는 서버(`ade.mode=app`)에서만 지원합니다 |
| 로그 | `sudo ade logs` |
| 저장소를 더하거나 token을 바꾸기 | `sudo ade edit`로 고치고 `sudo ade check`, `sudo ade restart` |
| ChatGPT 구독으로 Codex를 쓰려고 로그인하기 | `sudo ade codex-login`([ChatGPT 구독으로 Codex 실행하기](guide.md#chatgpt-구독으로-codex-실행하기)). 로그인이 끝났다는 실패가 나오면 다시 한다 |
| 최신 release로 올리기, 올리기 전으로 돌아가기 | `sudo ade update`([release와 업데이트](#release와-업데이트)), `sudo ade rollback`([올린 버전을 되돌리기](#올린-버전을-되돌리기)) |
| 기록을 백업하기, 되돌리기 | 저절로 한다. `sudo ade backup`, `sudo ade restore`([백업과 되살리기](#백업과-되살리기)) |
| 끄기, 켜기 | `sudo ade stop`, `sudo ade start` |

### release와 업데이트

`main`에 병합한 것이 CI를 통과하면 GitHub Actions가 태그와 [release](https://github.com/tlswltjq/spring-ade/releases)를 만든다(`.github/workflows/release.yml`). 앞의 release 뒤에 병합한 PR의 목록이 함께 적힌다. 서버에서 `sudo ade update`를 하면 그 가운데 GitHub가 Latest로 표시한 것을 설치한다. CI가 실패했거나 아직 도는 것은 받지 않는다. 이미 최신이면 서버를 끊지 않고 끝난다.

- 끝자리(`v0.1.3`의 3)는 release마다 저절로 하나 오른다. 크게 바뀌었을 때는 PR에서 `build.gradle.kts`의 `version = "0.1"`을 `"0.2"`로 고친다. 병합하면 `v0.2.0`이 된다.
- CI가 도는 동안 여럿을 병합하면 마지막 것만 이어서 돌고, 그 release에 모두 들어간다. release를 만드는 것만 실패했으면 GitHub의 Actions에서 Release를 다시 돌린다. 그냥 두어도 다음 release에 들어간다.
- 문제가 있는 release는 GitHub에서 앞의 release를 고쳐 "Set as the latest release"를 고른다. 그러면 아직 올리지 않은 서버가 받지 않는다. 다음에 병합하면 새 release가 다시 Latest가 되므로, 문제를 고치거나 롤백 PR부터 병합한다. 이미 올린 서버는 그것으로 내려가지 않는다. `sudo ade rollback`으로 돌아간다.
- release가 아닌 branch나 태그를 시험하려면 `sudo ADE_REF=<이름> ade update`를 한다. 첫 release(`v0.1.0`)보다 앞의 것은 되지 않는다. 다음 `sudo ade update`는 다시 최신 release로 올린다. 그 branch가 최신 release보다 앞서 있으면 새 release가 나올 때까지 그대로 있다. DB의 모양을 바꾸는 branch는 기록이 있는 서버에서 시험하지 않는다. release로 올린 뒤 서버가 켜지지 않을 수 있다.
- release가 없던 때에 설치한 서버도 `sudo ade update`를 한 번 하면 이 방식이 된다. "아직 release가 없습니다"가 나오면 CI가 끝난 뒤에 다시 한다. 돌던 서버는 그대로다.

### 올린 버전을 되돌리기

`sudo ade update`는 새 버전을 다 만들 때까지 전의 서버를 켜 둔다. 바꿔 끼우기 직전에 기록을 백업하고, 켜진 적이 있는 전의 버전을 `/home/ade/previous`에 하나 남긴다. 새 버전이 켜지지 않거나 문제가 있으면 `sudo ade rollback`으로 돌아간다. 저절로 돌아가지는 않는다.

- 새 버전이 DB의 모양을 바꾸지 않았으면 기록은 그대로다. 바꿨으면 기록도 올리기 전의 것으로 되돌린다. 어느 쪽인지 먼저 보여 주고 묻는다. 되돌린 기록은 [백업에서 되살린](guide.md#백업에서-되살리면) 것과 같다.
- 고친 버전이 나오면 다시 `sudo ade update`를 한다.
- 저장소에 `setup`, `allowed-hosts`, `default-agent`를 적었으면, 그것을 모르는 버전으로 돌아갔을 때 서버가 모르는 설정이라며 켜지지 않는다. `sudo ade edit`로 그 값들을 지우고 `sudo ade start`를 한다. 그 버전은 Java 21만 있으므로 다른 언어의 저장소는 다시 올릴 때까지 뺀다.
- `rollback`이 있는 버전으로 처음 올릴 때는 돌아갈 버전이 없다. 그다음부터 된다.

### 디스크가 차면

디스크에 5GB보다 적게 남으면(`ade.worker.min-free-disk`) 새 작업을 시작하지 않고 기다린다. 10GB보다 적게 남으면 `sudo ade status`가 무엇이 쓰는지 보여 준다. 자리가 나면 저절로 시작한다. ADE가 쓰는 것 가운데 지워도 다시 만들어지는 것은 아래와 같다.

- image를 만들 때 남은 것: `sudo docker builder prune`. 다른 프로그램이 이 서버에서 image를 만들면 그것도 지워진다.
- 받아 둔 라이브러리: 서버를 끄고 `sudo docker volume rm $(sudo docker volume ls -q -f name=^ade-gradle)`. 다음 작업이 처음부터 다시 받는다.

`docker volume prune -a`는 쓰지 않는다. DB가 꺼져 있으면 기록이 든 volume `ade_db`까지 지운다. `docker system prune -a`는 agent의 image를 지워, `sudo ade update`를 해야 다시 만들어진다.

작업 공간(`/home/ade/.ade/tasks/<작업 id>`)은 PR을 연 작업의 것은 서버가 지우고, 검증을 통과하지 못했거나 push하지 못한 작업의 것은 agent가 고친 파일이 거기에만 있어 남긴다. 그런 작업이 쌓였으면 화면에서 그 작업이 끝났는지 보고 폴더를 지운다. 고친 파일은 사라지고, `retry`하면 처음부터 다시 한다.

### 백업과 되살리기

작업의 기록(DB)을 한 시간마다 `/home/ade/backups`에 백업한다. 마지막 24개와, 그보다 오래된 것은 하루에 하나씩 14일 치를 남기고 지운다. 마지막으로 백업한 때와 실패는 `sudo ade status`에 나온다.

- `sudo ade restore`는 마지막 백업으로, `sudo ade restore /home/ade/backups/ade-20261226T080000Z.sql.gz`는 그 백업으로 되돌린다. 이름의 시각은 UTC다. 지금의 기록을 먼저 백업하고 그 파일의 이름을 보여 준다. 잘못 되돌렸으면 그 파일로 다시 되돌린다.
- 되돌린 서버는 백업한 뒤에 이미 한 일을 다시 하지 않는다. 무엇이 달라지는지는 [백업에서 되살리면](guide.md#백업에서-되살리면)에 있다.
- token을 적은 `ade-local.yml`은 백업에 넣지 않는다. 기록에 지금 쓰는 token이 섞여 있으면 백업하지 않고 실패한다. 이슈의 글과 agent의 응답, 검증의 출력은 백업에 있다. 비공개 저장소면 백업도 남에게 보이지 않게 둔다.
- 백업은 같은 디스크에 있다. 서버나 디스크를 잃으면 함께 사라진다. 가끔 내 컴퓨터로 옮겨 둔다: `ssh ubuntu@<주소> "sudo sh -c 'cat \$(ls /home/ade/backups/*.sql.gz | tail -n 1)'" > ade.sql.gz`

새 서버로 옮기려면 옛 서버를 끄고(`sudo ade stop`, `sudo systemctl disable ade`) `sudo ade backup`으로 마지막 기록까지 백업한다. 새 서버에 설치한 뒤 옮긴 파일로 `sudo ade restore ade.sql.gz`, 그다음 `sudo ade setup`을 한다. 두 서버를 함께 켜면 같은 일을 둘이 한다.

DB가 망가져 아예 뜨지 않으면 DB를 비우고 되살린다. 마지막 백업 뒤의 기록은 잃는다.

```
sudo ade stop
cd /home/ade/spring-ade
sudo docker compose -f docker/compose.yml rm -sf db
sudo docker volume rm ade_db
sudo ade restore
```

GitHub Actions의 ARM Ubuntu 24.04에서 이 설치를 돌려 서버가 켜지고 다시 켜지는 것, 백업하고 되살리는 것, 켜지지 않는 버전에서 돌아가는 것, container의 격리를 확인한다(`.github/workflows/install.yml`). 20.04는 Docker 28.1이 있던 OCI의 ARM 서버에서 한 번 확인했다. 실제 token으로는 아직 해 보지 않았다.

## 자주 나는 문제

| 보이는 것 | 할 일 |
| --- | --- |
| `./gradlew: cannot execute: required file not found` | 예전에 Windows의 git으로 받은 폴더라 줄바꿈이 바뀌었다. Ubuntu 안에서 `git clone`으로 새로 받는다. |
| `port is already allocated` | 3307을 다른 프로그램이 쓴다. `docker/.env`에 `ADE_DB_PORT=3317`처럼 적고 `ade-local.yml`의 주소도 바꾼다. |
| `Port 8080 was already in use` | `SERVER_PORT=8081 ./gradlew bootRun`으로 켜고, `curl`의 주소도 `8081`로 바꾼다. |
| 의존성을 받다가 `403` | agent와 검증은 허용한 주소에만 연결된다. `docker logs ade-proxy`에서 막힌 주소를 보고, 믿을 수 있으면 `docker/.env`의 `ADE_EXTRA_ALLOWED_HOSTS`에 더한 뒤 `up -d --wait`를 다시 한다. |
| agent나 검증이 밖에 연결할 때 TLS나 인증서 오류 | proxy가 그 주소에 닿지 못했거나, 허용하지 않은 이름이라 끊었다. `docker logs ade-proxy`에서 `503`이면 앞의 것이고, `terminate`면 뒤의 것이다. |
| 검증이 `exit 137`로 끝남 | memory가 모자라다. `ade.container.memory`나 WSL의 memory를 늘린다. |
| PR이 열리지 않고 `LIMIT_EXCEEDED` | 구독의 한도를 다 썼다. 초기화되면 저절로 다시 실행한다. |
