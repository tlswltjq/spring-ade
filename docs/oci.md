# browser만으로 OCI에 켜기

내 컴퓨터에 아무것도 설치하지 않고, web browser로 Oracle Cloud(OCI)에 서버를 만들어 ADE를 켜 두는 순서다. 이렇게 정한 이유는 [#119](https://github.com/tlswltjq/spring-ade/issues/119)에 있다.

> 실제 OCI 계정으로는 아직 해 보지 않았다. 서버 안의 설치는 GitHub Actions의 ARM Ubuntu에서, 서버를 만드는 script는 OCI의 API를 흉내 내어 확인했다. Console의 메뉴 이름은 Oracle의 문서를 보고 적었다. 휴대폰의 browser에서 되는지도 모른다.

필요한 것은 OCI 계정(관리자), Claude의 유료 구독, 작업을 맡길 GitHub 저장소다. 기다리는 시간까지 30분쯤으로 본다.

## 1. 서버를 만든다

[OCI Console](https://cloud.oracle.com)에 로그인한다. 오른쪽 위에서 region이 home region인지 보고, Developer tools 단추에서 Cloud Shell을 연다. browser 안에 terminal이 나온다. 아래를 붙여 넣는다(Windows는 `Ctrl+V`나 `Shift+Insert`).

```
git clone https://github.com/tlswltjq/spring-ade.git && spring-ade/deploy/oci/create.sh
```

만들 것을 보여 주고 물어본다. `y`를 누르면 ARM 서버 하나(2 OCPU, memory 12GB, 디스크 50GB)와 network를 만든다.

- 이 크기는 [무료 한도](https://docs.oracle.com/en-us/iaas/Content/FreeTier/freetier_topic-Always_Free_Resources.htm) 안이다. 한도는 계정 전체의 합이라, 이미 쓰는 서버나 디스크가 있으면 만들기 전에 보여 준다. 돈이 걱정되면 그때 멈춘다.
- "무료 서버의 자리가 없습니다"가 나오면 나중에 `spring-ade/deploy/oci/create.sh`만 다시 실행한다. Oracle은 기다리거나, 종량제(Pay As You Go)로 바꾸라고 안내한다.
- `git clone`이 되지 않으면 창 위의 Network가 Public Network인지 본다.

## 2. 서버에 들어간다

이 서버는 인터넷에서 들어오는 port가 하나도 없다. Cloud Shell을 서버와 같은 network에 연결해 들어간다.

1. Cloud Shell 창 위의 **Network**에서 **Ephemeral Private Network Setup**을 고른다.
2. VCN과 subnet에서 `spring-ade`를 고르고 연결한다. 연결되면 창 위의 Network가 바뀐다.
3. 아래를 실행한다. 설치가 끝날 때까지(10분쯤) 기다렸다가 서버의 terminal이 나온다.

```
spring-ade/deploy/oci/connect.sh
```

이 연결은 Cloud Shell을 닫으면 사라진다. 다음에 들어올 때도 1번부터 한다.

## 3. 저장소와 token을 넣는다

```
sudo ade setup
```

하나씩 묻는다. Claude와 GitHub의 token은 나오는 주소를 browser의 다른 tab에서 열어 만들고 붙여 넣는다. 만드는 방법은 [처음 켜는 순서의 3번](running.md#3-token-두-개를-만들어-ade-localyml에-적는다)에도 있다. token은 서버의 설정 파일에만 남고 OCI의 Console에는 남지 않는다. 점검을 통과하면 서버가 켜지고 에이전트가 등록된다.

이제 Cloud Shell을 닫아도 된다. 맡길 이슈에 `/ade`라고 댓글을 쓰면 시작하고, 결과를 댓글로 답한다. PR을 고치는 것도 PR에 `/ade`로 시킨다. 첫 작업을 고르는 요령은 [처음 켜는 순서](running.md#6-첫-작업을-맡긴다)에 있다.

## 그 뒤

- 상태, 로그, 새 버전으로 올리기는 서버에 들어가 [`ade` 명령](running.md#서버에-설치해-두기)으로 한다. 현황 화면은 `sudo ade ui`로 terminal에서 본다. browser로 보는 방법은 없다. 로그인이 없는 서버를 밖에 열지 않기 위해서다.
- 7일 동안 CPU, network, memory를 모두 20%보다 적게 쓰면 Oracle이 유휴 서버로 보고 회수할 수 있다. 맡긴 작업이 없으면 여기에 걸릴 수 있다. 맡긴 작업의 기록과 그 백업이 서버에만 있으므로, 중요한 것은 PR과 이슈에 남기거나 [백업을 옮겨 둔다](running.md#백업과-되살리기).
- 서버에 들어가는 SSH key는 Cloud Shell의 홈 폴더(`~/.ssh/spring-ade`)에만 있다. Cloud Shell을 6개월 넘게 쓰지 않으면 Oracle이 알린 뒤 60일이 지나 지운다. key가 없으면 서버에 들어갈 수 없다.

## 지우기

서버와 작업의 기록, 넣은 token이 모두 사라진다. 되돌릴 수 없다.

1. Cloud Shell이 `spring-ade`의 network에 연결되어 있으면 창 위의 **Network**에서 Public Network로 바꾼다. 연결된 채면 network를 지우지 못할 수 있다.
1. Console의 메뉴에서 Developer Services > Resource Manager > Stacks를 열고 `spring-ade`를 고른다.
1. **Destroy**를 누르고 끝날 때까지 기다린다.
1. 그 stack을 지운다(Delete stack).
1. Claude와 GitHub의 token은 각 사이트에서 폐기한다.
