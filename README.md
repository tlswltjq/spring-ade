# spring-ade

GitHub 이슈 등록부터 PR 병합까지의 흐름을 대신 진행하는 서버입니다. AI 코딩 에이전트(Claude Code, Codex)에게 작업을 맡기고, 결과를 검증하고, 사람의 판단이 필요한 것만 사람에게 묻습니다.

![작업 화면. 중단된 실행을 이어받아 PR을 열고, CI 실패와 댓글 요청을 처리한 뒤 병합된 모습입니다. 체험용 가짜 데이터입니다.](docs/images/task.png)

## 주요 기능

- **이슈 분류**: 새 이슈의 종류와 등급(T1~T4)을 정해 라벨과 댓글로 남깁니다.
- **작업 실행**: 이슈에 `ade` 라벨을 붙이거나 `/ade`라고 댓글을 쓰면 에이전트가 코드를 고치고 서버가 PR을 엽니다.
- **PR 검사**: 서버가 테스트를 직접 실행하고, 코드를 작성하지 않은 에이전트가 리뷰합니다. 외부에서 연 PR도 같은 기준으로 리뷰합니다.
- **병합과 승인 요청**: 규칙을 통과한 PR은 자동 병합하고, 나머지는 이유와 함께 사람에게 넘깁니다.
- **복구**: 서버가 멈추거나 사용 한도에 걸려도 이어서 처리합니다.

이슈 분류, `ade` 라벨, PR 리뷰, 자동 병합은 GitHub App으로 연결한 저장소에서 켤 수 있습니다.

> 지금까지는 가짜 에이전트와 가짜 GitHub로 확인했습니다. 실제 계정과 저장소를 사용한 전체 확인([#7](https://github.com/tlswltjq/spring-ade/issues/7))은 아직 하지 않았습니다.

## 체험하기

Docker만 있으면 됩니다. GitHub와 에이전트는 가짜라서 계정이나 토큰이 필요 없습니다.

```bash
git clone https://github.com/tlswltjq/spring-ade.git && cd spring-ade
docker compose -f demo/compose.yml up -d --build --wait
```

1. 가짜 GitHub(http://localhost:8091)에서 이슈 #101을 열고 `/ade`라고 댓글을 씁니다.
2. ADE(http://localhost:8090)에서 진행 상황을 봅니다.

다 봤으면 지웁니다.

```bash
docker compose -f demo/compose.yml down -v --rmi local
```

## 문서

| 하려는 것 | 문서 |
| --- | --- |
| 무엇을 왜 만드는지 알아보기 | [의도](INTENT.md) |
| 내 저장소에 연결하기 | [처음 켜는 순서](docs/running.md) |
| 기능, 설정, API 찾아보기 | [사용 설명서](docs/guide.md) |
| 구조와 설계 이유 알아보기 | [구조](docs/architecture.md) |
| 이슈 등록부터 병합까지의 규칙 확인하기 | [이슈와 PR 처리 방법](CONTRIBUTING.md) |
| Oracle Cloud에 설치하기 | [OCI](docs/oci.md) |

## 기술 스택

Kotlin, Spring Boot, MySQL, Docker
