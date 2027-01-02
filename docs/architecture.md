# 구조

코드를 읽거나 고치기 전에 보는 문서다. 쓰는 방법과 설정값은 [사용 설명서](guide.md)에, 처음 켜는 순서는 [running.md](running.md)에 있다. 결정의 자세한 이유는 링크한 이슈에 있다.

- [한눈에](#한눈에)
- [작업 하나가 PR이 되기까지](#작업-하나가-pr이-되기까지)
- [GitHub App](#github-app)
- [이슈 분석](#이슈-분석)
- [열린 이슈 수집](#열린-이슈-수집)
- [코드의 배치](#코드의-배치)
- [주요 결정과 이유](#주요-결정과-이유)
- [고칠 때 지켜야 할 것](#고칠-때-지켜야-할-것)
- [자주 고칠 곳](#자주-고칠-곳)
- [Claude가 대신 정한 것](#claude가-대신-정한-것)
- [아직 모르는 것](#아직-모르는-것)

## 한눈에

agent를 똑똑하게 만드는 것이 아니라, 오래 걸리고 자주 실패하는 agent의 실행을 끝까지 책임지는 서버다.

```mermaid
flowchart LR
    user([사람]) -->|POST /tasks| server
    subgraph pc [이 컴퓨터]
        server[Spring Boot 서버 하나] <--> db[(MySQL: 기다리는 작업, 시도, 자원)]
        server -->|시도마다 새로| agent[agent container]
        server -->|검증마다 새로| check[검증 container]
        agent --> proxy[proxy: 허용한 주소만]
        check --> proxy
    end
    proxy --> model[모델 API, 라이브러리 저장소]
    server -->|이슈 분석| model
    server -->|이슈와 댓글 읽기, 답하기, push, PR| github[GitHub]
```

말은 이렇게 쓴다.

| 말 | 뜻 | table |
| --- | --- | --- |
| 작업(task) | PR 하나로 끝낼 일 | `task` |
| 시도(attempt) | 작업을 위해 agent를 한 번 실행한 것. token과 비용은 여기에 남는다 | `task_attempt`와 `_usage`, `_quota`, `_check`. 실행 중에 마지막으로 한 일은 `attempt_activity`, 서버가 지금 실행하는 검증은 `check_progress`(설정을 확인하는 검증도 여기에 적는다) |
| 에이전트(agent) | 역할, 실행기, 모델, 도구, 자원, 상한을 묶은 등록 정보. 고치면 새 버전이 생긴다 | `agent`, `agent_version` |
| PR | 작업이 GitHub에 연 PR과 그 뒤의 일(병합, 닫힘, 사람의 commit). GitHub에서 읽어 적는다 | `pull_request` |
| 고치기(fix) | 이미 연 PR에서 agent를 다시 실행하는 일. CI가 실패했거나, 병합 전 리뷰가 고칠 것을 적었거나, 목표의 PR이 충돌하거나, 사람이 댓글로 시켰을 때 고쳐 commit을 더하고, 병합하기 전에 리뷰한다. 작업의 `fix_number`가 0이 아니면 고치는 중이거나 고친 적이 있다 | `task_fix` |
| 자원(resource) | agent가 쓰는 구독이나 API key. 값은 설정에 있고 DB에는 이름만 있다 | `resource` |
| 분석(analysis) | 이슈를 읽고 작업으로 나눈 제안을 내는 일 | `analysis`, `analysis_question`, `analysis_proposal` |

## 작업 하나가 PR이 되기까지

```mermaid
stateDiagram-v2
    [*] --> QUEUED: 접수
    QUEUED --> RUNNING: 자원을 예약하고 꺼낸다
    RUNNING --> PUSHED: 검증을 통과하고 push했다
    PUSHED --> PR_OPENED
    PR_OPENED --> QUEUED: CI가 실패했다, 댓글로 시켰다, 병합 전에 리뷰한다
    RUNNING --> PR_OPENED: 고친 commit을 push했거나 고칠 것이 없었다, 리뷰가 끝났다
    RUNNING --> NO_CHANGES: 바꿀 것이 없었다
    RUNNING --> QUEUED: 검증 실패, 사용 한도, 서버가 멈춤
    RUNNING --> ASKED: 사람에게 물었다
    ASKED --> QUEUED: 답을 받았다
    ASKED --> CANCELED
    RUNNING --> FAILED
    QUEUED --> CANCELED
    RUNNING --> CANCELED
    FAILED --> QUEUED: retry, PR에 댓글로 시켰다
    FAILED --> CANCELED: 다시 맡기지 않기로 했다
    CANCELED --> QUEUED: retry, PR에 댓글로 시켰다
```

고치기를 기다리는 사이에 PR이 끝나면 `QUEUED`에서 `PR_OPENED`로 돌아간다. `QUEUED`와 `PUSHED`에서 바로 `FAILED`가 되기도 한다. 자원의 설정이 바뀌어 실행할 수 없거나, GitHub가 PR을 거절했을 때다. 허용하는 전이는 `TaskStatus.canMoveTo`에 있다.

`RunNextTask`가 아래를 차례로 부른다. 이 파일부터 읽으면 된다.

| 순서 | class | 하는 일 |
| --- | --- | --- |
| 1 | `TaskClaimer` | 앞의 작업(`after`)이 모두 끝난 것만, 오래 기다린 작업부터 보고, 지금 자원이 있는 것을 꺼낸다. 이어 쓸 결과가 있는 작업이면(아래의 "서버가 멈추면") 예약하지 않고 3번부터 한다 |
| | `ResourceReserver`, `ResourceState` | 자원을 잠그고 쓸 수 있는지 본 뒤 자리와 예산을 예약한다. 맡긴 에이전트의 자원을 쓸 수 없으면 `fallback`을 본다 |
| | `TaskBudgetReader`, `TaskBudget` | 작업과 속한 목표에 남은 금액으로 에이전트의 상한을 줄인다. 꺼내는 쪽(`TaskClaimer`)과 기다리는 이유를 말하는 쪽(`WaitReader`)이 함께 쓴다. 새로 맡길 수 있는지(`WorkReadinessReader`)도 같은 식으로 본다 |
| 2 | `AttemptRunner` | 작업 공간과 prompt를 준비하고(`TaskPreparer`, `PromptWriter`), container에서 agent를 실행하고, 결과와 쓴 양을 저장한다 |
| 3 | `TaskInquirer` | agent의 마지막 응답에 질문이 있으면 적고 멈춘다. 아래로 가지 않는다. [사람에게 물을 때](#사람에게-물을-때)에 적었다 |
| 4 | `ChangeVerifier` | 바뀐 폴더와 거기에 기대는 폴더(`depends-on`)의 검증 명령을 새 container에서 실행하고, 무엇이 통과했고 무엇을 왜 실행하지 않았는지를 시도에 남긴다(`Verification`). 화면의 근거(`TaskEvidence`)가 이것을 쓴다. 실패하면 `FailedCheckRecorder`가 출력을 시도에 적고 작업을 `QUEUED`로 돌린다. 다음 시도의 `TaskPreparer`가 그 출력을 prompt에 넣고 작업 공간을 그대로 이어 쓴다 |
| | `NoChangeExaminer` | 바뀐 파일이 없으면 agent가 든 근거(`AgentNoChange`)가 시작한 commit에 있는지 보고, `ChangeVerifier`로 그 파일들의 검증을 돌려 `NoChangeResult`를 정한다. 실패해도 agent를 다시 부르지 않는다 |
| 5 | `TaskDeliverer` | 취소를 닫고, commit해서 push하고, PR을 연다(`PullRequestOpener`) |

바뀐 파일이 없다는 것은 검증을 돌리기 전에 시도에 적는다(`task_attempt.found_no_changes`). 검증하다 서버가 멈췄다 켜지면 검증이 남긴 파일을 agent가 고친 것으로 보지 않고 지운 뒤 다시 확인하고, push하지 않는다. 확인한 결과는 `NO_CHANGES`로 옮기는 transaction에서 함께 적는다.

앞의 작업은 여럿일 수 있고(`task_prior`), 모두 끝나야 꺼낸다. 하나라도 멈추면 그것이 풀릴 때까지 시작하지 않는다. 끝났는지는 저장해 두지 않고 꺼낼 때마다 SQL로 본다(`TaskSql`). 연 PR이 `MERGED`거나, `NO_CHANGES`이고 `no_change_result`가 `EXPLAINED`나 `UNCONFIRMED`가 아니면 끝난 것이다. 그 둘은 실패한 작업처럼 멈춘 것으로 보고, 사람이 끝난 것으로 하거나(`NoChangeAcceptor`) 새로 맡기면 이어진다. 값이 없는 것은 이 규칙이 생기기 전의 작업이고 끝난 것이다. `PriorTask`와 `NoChangeResult.opensFollowers`가 같은 조건의 Kotlin 쪽이다. 이유를 보여 줄 때(`WaitReader`)와 셀 때(`RunStateRepository`)도 같은 조건을 쓴다. PR의 병합은 `PullRequestTracker`가 알아챈다.

agent를 실행하는 쪽은 이렇게 이어진다. `CliAgentRunner`가 실행기를 고르고, `ClaudeCliAgentRunner`와 `CodexCliAgentRunner`가 명령과 결과를 다루고, `DockerAgentContainers`가 container를 띄운다. 출력을 읽는 것은 `ClaudeOutput`과 `CodexSession`이다. ChatGPT 구독으로 실행할 때는 `CodexLogins`가 서버의 로그인 폴더를 읽고, 만료가 가까우면 갱신한 뒤 agent에 넣을 사본을 만든다.

agent가 도구를 쓰면 그 둘이 `AgentActions`로 읽어 `ActivityTrail`에 넘긴다. 모르는 모양은 넘어간다. `ActivityTrail`은 시도마다 thread 하나를 두고, 새로 한 일이 있을 때만 3초에 한 번 `attempt_activity`에 마지막 것을 적는다. 출력을 읽는 thread는 DB를 기다리지 않고, 적지 못해도 실행은 그대로 한다. 외래 키가 없는 것은 일부러다. 있으면 적을 때마다 `task_attempt`의 행을 잠가 시도를 끝내는 트랜잭션과 서로 기다린다. 그래서 늦게 적힐 수 있고, 읽을 때 `RUNNING`인 시도의 것만 본다.

정해진 때에 도는 일은 `WorkerScheduler`에 있다(지표는 `MetricsScheduler`, 프로젝트의 확인은 `VerificationScheduler`). 저마다 다른 thread를 쓴다.

| 일 | 때 |
| --- | --- |
| 작업 실행 | 끝나고 1초 뒤. `ade.worker.concurrency`만큼 함께 돈다 |
| 분석 실행 | 끝나고 1초 뒤. 하나만 돈다 |
| `PUSHED`로 남은 작업의 PR 열기, 백업에서 되살린 작업이 연 PR 찾기 | 1분마다 |
| 열린 PR과 그 CI, 댓글을 읽고 고치기 시작, PR의 리뷰와 병합(`PullRequestTracker`) | 1분마다 |
| 외부 PR을 찾아 작업을 붙이기(`OutsidePullRequestFinder`) | 1분마다. PR을 리뷰하는 프로젝트만 |
| 리뷰 결과를 알리기 전에 병합된 PR에 그 결과 남기기(`LateVerdictReporter`) | 1분마다. PR과 병합 뒤 CI를 확인한 다음 |
| 충돌한 PR을 기준 branch와 견주기(`ConflictComparer`) | 1분마다. 두 commit이 그대로면 다시 견주지 않는다 |
| 이슈에 댓글로 맡긴 것 접수(`IssueRequestSubmitter`) | 1분마다 |
| 새 이슈를 분류할 것으로 접수하고 붙이지 못한 라벨 붙이기(`IssueCollector`, `TriageLabeler`). `ade.mode=app`에만, `TriageScheduler`에 있다 | 1분마다 |
| `ade` 라벨이 붙은 이슈의 작업 시작과 취소(`IssueAssigner`). 위와 같다 | 1분마다. 접수한 바로 뒤 |
| `needs-human` 라벨을 붙이고 떼기, 라벨을 뗀 것을 답으로 받기(`NeedsHumanKeeper`). 위와 같다 | 1분마다. 다른 일과 따로 돈다 |
| 접수한 이슈 분류(`TriageNextIssue`). 위와 같다 | 끝나고 1초 뒤. 하나만 돈다 |
| 작업을 맡긴 이슈 가운데 제목을 모르는 것 읽기(`IssueTitleCollector`) | 1분마다. 저장소마다 20개까지 |
| 적어 둔 답을 이슈와 PR에 달기(`ReplySender`) | 1분마다 |
| 맡은 worker가 없는데 `RUNNING`으로 남은 작업 정리 | 1분마다 |
| 기다리는 수와 자원의 상태를 지표로 내보내기 | 15초마다 |
| GitHub App의 설치와 저장소를 GitHub에 맞추기(`InstallationSynchronizer`). `ade.mode=app`에만, `InstallationScheduler`에 있다 | 켤 때와 5분마다 |
| 받아 둔 webhook 처리(`DeliveryHandler`). 위와 같다 | 3초마다 |
| 화면에서 적었거나 작업 중에 발견한 문제를 GitHub 이슈로 등록(`IssueFiler`). `ade.mode=app`에만, `IssueFilingScheduler`에 있다 | 1분마다 |
| 프로젝트의 설정 확인(`RunNextVerification`). `ade.mode=app`에서만 돈다 | 끝나고 1초 뒤. 작업과 따로 하나만 돈다 |

### 이슈에 댓글로 맡길 때

`IssueRequestSubmitter`가 저장소마다 지난번에 읽은 뒤의 댓글을 한 번에 읽는다(`issue_watch`). 읽은 곳은 GitHub가 알려 준 시각으로 적어, 이 컴퓨터의 시계와 어긋나도 놓치지 않는다. 처음 본 때도 GitHub의 시각이다. 겹쳐 읽은 댓글은 주소로 가린다. 접수는 API와 같은 `TaskSubmitter`가 하고, `/ade #12, #13 뒤에`처럼 적은 번호마다 앞의 작업을 찾는 것은 `TaskSequencer`가 한다. 첫 줄이 `/ade 분석`뿐이면 `AnalysisSubmitter`가 한다. 이 이슈에 이미 맡긴 일이 있으면(`WorkOverlaps`) 그 PR을 GitHub에서 한 번 다시 읽어 본 뒤에도 열려 있을 때만 맡지 않고 알리고, 첫 줄이 `/ade 별도 작업`뿐이면 그래도 맡는다. 질문의 답이면 접수하지 않고 [답으로 받는다](#사람에게-물을-때). PR의 댓글도 함께 읽히지만 답만 보고, 나머지는 `ReviewFixStarter`에 둔다. 같은 트랜잭션에서 댓글을 처리한 것(`issue_request`)과 답(`reply`)을 적는다. 끝난 결과는 `TaskMover`가, 분석은 끝내는 곳(`AnalysisFinisher`, `AnalysisClaimer`, `AnalysisCanceler`)이 상태를 바꾸면서 `IssueReporter`로 적는다.

### PR을 연 뒤에 고칠 때

`PullRequestTracker`가 열린 PR을 1분마다 보고 고칠 것을 찾는다. 사람이 시킨 것을 먼저 본다.

| class | 찾는 것 |
| --- | --- |
| `ReviewFixStarter` | 일을 시킬 수 있는 사람(`RequestPolicy`)이 `/ade`로 시킨 댓글이나 Request changes로 제출한 리뷰. 사람마다 마지막 결정(`PullRequestTalk.verdicts`)만 보므로, 나중에 Approve하거나 취소(Dismiss)한 것은 시킨 것이 아니다. `/ade`로 시작하는 Request changes도 같다. 차례를 기다리는 사이에 그랬으면 고치지 않고 그만둔다(`isWithdrawn`). 취소한 리뷰의 글은 agent에 넘기지 않는다. 아직 넘기지 않은 글을 모아 하나로 한다. [질문의 답](#사람에게-물을-때)은 빼고, 넘기지도 않는다 |
| `CiFixStarter` | 마지막 commit의 CI 실패. 로그에서 실패한 테스트와 끝부분을 읽는다. 로그가 하나도 없으면 시작하지 않고 가끔 다시 본다(`MissingLogs`) |

찾으면 `FixStarter`가 `task_fix`에 적고 작업을 `QUEUED`로 돌린다. 그 뒤는 위의 표와 같은 코드이고 다른 것은 셋이다.

- `TaskPreparer`가 기준 branch가 아니라 PR의 마지막 commit에서 작업 공간을 만들고, prompt에 실패한 로그나 시킨 댓글을 넣는다. 사람이 시켰거나 Goal에 속한 PR이 기준 branch와 충돌하면 아래처럼 다르게 시작한다.
- `TaskDeliverer`가 PR이 아직 열려 있는지 보고(`FixGuard`) push한 뒤 바로 `PR_OPENED`로 간다. `PUSHED`를 거치지 않는다.
- PR이 끝났거나 branch가 바뀌었으면 `FixDroppedException`으로 그만두고 `PR_OPENED`로 돌아간다. 실패가 아니다.

충돌한 PR은 `GitWorkspaceManager`가 기준 branch의 최신 commit에 PR을 합친 작업 공간을 만든다. 충돌한 곳이 표시된 처음 상태는 commit으로 만들어 clone의 `refs/ade/merges/<작업 id>`에 둔다. 서버를 다시 켜도, 검증이 실패해 이어 고쳐도 이것을 보고 합치던 것을 안다. 작업 공간의 HEAD는 기준 branch의 commit이라, 바뀐 파일(`changedFiles`)이 곧 PR이 새 기준 branch와 다른 파일이다. 처음 상태에서 달라진 것이 없으면 답만 한 것으로 본다. push할 때는 PR의 commit과 기준 branch의 commit을 부모로 하는 commit 하나를 만든다. 표시가 남았는지는 `ChangeVerifier`가 검증하기 전에 본다.

사람이 고르기 전에 볼 비교는 `ConflictComparer`가 만들어 `conflict_comparison`에 적는다. 충돌은 `PullRequestTracker`가 알아채고, 비교는 다른 thread에서 해 PR을 따라가는 일을 늦추지 않는다. `GitConflictComparisons`가 clone 안에서 `git merge-tree`로 합쳐 볼 뿐 작업 공간도 branch도 바꾸지 않는다. PR과 기준 branch의 마지막 commit이 바뀌면 새로 견주고, 같은 두 commit에서 실패한 것은 세 번까지만 해 본다. 화면(`ConflictPage`)은 DB만 읽고, 적힌 PR commit이 지금과 다르면 쓰지 않는다.

같은 일을 두 번 하지 않게 하는 것은 셋이다.

- `task_fix`의 유일 제약이 같은 commit의 CI 실패와 같은 댓글을 한 번만 받는다. 그만둔(`DROPPED`) 것은 다시 받는다.
- `GitWorkspaceManager`의 `--force-with-lease`가 고치기 시작한 commit 바로 위에만 push한다. push한 뒤 저장하기 전에 멈췄으면, branch의 마지막 commit이 서버가 그 위에 만든 것인지 보고 이미 push한 것으로 여긴다. 기준 branch를 합친 commit이면 첫째 부모를 본다.
- PR에 달 댓글은 `FixReporter`가 작업의 상태와 같은 트랜잭션에서 `reply`에 적고, `ReplySender`가 나중에 단다. 댓글마다 보이지 않는 표시를 넣고, 달기 전에 그것을 찾는다.

### Goal에 속한 작업

작업의 `goal_id`는 접수할 때 정한다. Goal이 나눈 이슈(`goal_issue`)면 누가 맡겼든 그 Goal의 것이다. 끝나거나 멈춘 Goal의 이슈를 사람이 새로 맡기거나 다시 시키면 Goal과 상관없는 보통 작업이 된다.

- **언제 일하나.** `GoalGate`가 정한다. Goal이 `ACTIVE`나 `ASKING`일 때만 꺼내고, 고치기와 리뷰를 시작하고, 병합한다. 지시가 바뀐 동안(`goal.revising_since`)에는 나누는 작업만 한다. 사람이 PR의 댓글로 시킨 것은 Goal이 멈췄어도, 금액이 남지 않았어도 한다. 꺼내는 SQL의 조건은 `TaskSql.GOAL_READY`이고, 바꾸는 트랜잭션의 끝에서 Goal을 잠그고 다시 본다.
- **얼마까지 쓰나.** `GoalSpending`이 그 Goal의 모든 시도를 더한다. 실행 중이거나 얼마를 썼는지 모르는 시도는 쓸 수 있던 금액(`task_attempt.limit_usd`)만큼 쓴 것으로 센다. 시도에는 작업과 Goal 가운데 적게 남은 만큼만 준다. 1달러가 남지 않으면 작업을 실패로 끝내지 않고 `QUEUED`로 둔다.
- **충돌하면.** `ConflictFixStarter`가 스스로 풀기 시작한다. commit마다 한 번이고, 사람이 마지막으로 시킨 뒤로 `ade.worker.max-fixes`번까지다. 스스로 병합하는 프로젝트면 앞의 PR이 병합되기를 기다렸다가, [병합할 차례](#스스로-병합할-때)를 잡고 푼다. 푸는 사이에 다른 Goal의 PR이 병합되면 또 충돌하기 때문이다.
- **자동 병합.** 목표를 시작해도 자동 병합의 설정은 바꾸지 않는다. 목표의 PR도 다른 PR과 같은 기준으로 병합하거나 사람에게 넘긴다. 규칙의 `goal_only`는 목표의 PR만 병합하도록 사람이 고르는 것이다. 나머지 PR은 판정만 한다(`AutoMergePolicy.modeOf`). 지시를 적는 화면은 어디까지 스스로 병합할지를 미리 말한다(`GoalReader.readBoard`).

### 스스로 병합할 때

`AutoMerger`가 PR 하나를 한 번에 한 걸음씩 옮긴다. `PullRequestTracker`가 PR을 볼 때마다 부른다. 고칠 것이 있으면 고치는 것이 먼저다. 규칙은 프로젝트마다 `project_auto_merge`에, PR마다의 진행은 `auto_merge`에 있다.

PR을 어디까지 맡을지는 `ReviewMode` 하나(`project_auto_merge.mode`)로 정한다. ADE가 연 PR과 외부 PR에 따로 두지 않는다. 누가 만들었는지와 상관없이 같은 기준으로 검사하기로 했기 때문이다(`INTENT.md`).

| `ReviewMode` | ADE가 연 PR | 외부 PR |
| --- | --- | --- |
| `OFF`(기본값) | 리뷰하지 않는다. 대기 중이던 리뷰와 지적 고치기는 취소한다(`PullRequestTracker.dropNeedless`, 이미 시작했으면 `FixGuard`) | 작업을 붙이지 않는다. 대기 중이던 리뷰는 같이 취소한다 |
| `REVIEW` | 리뷰하고, 지적한 것을 한 번 고치고, 판정과 함께 사람에게 넘긴다 | 리뷰하고 판정을 댓글로 단다 |
| `MERGE` | 규칙과 범위에 맞으면 병합하고, 아니면 사람에게 넘긴다 | 맞으면 병합하고, 아니면 최종 결정권자에게 묻는다 |

사람이 병합할 PR도 리뷰를 마친 뒤에 넘긴다. 판정만 하는 프로젝트의 PR, 보호 경로의 파일을 바꾼 PR, 사람이 손댄 PR, CI가 없거나 GitHub가 병합을 막는 PR이다(`AutoMergeJudge.findManual`). 병합할 PR이 아니므로 차례를 기다리거나 기준 branch를 합치지 않는다. 그래서 여러 PR을 함께 리뷰할 수 있고, 합치느라 CI와 리뷰를 되풀이하지 않는다. 사람이 commit을 더했거나 판정까지 알리고 넘긴 PR은 충돌을 풀 때도 차례를 차지하지 않는다(`ConflictFixStarter`). 통과한 뒤에 `/ade`로 물으면 스스로 병합할 PR만 그 말을 보고 다시 리뷰한다. 사람이 병합할 PR은 다시 리뷰해도 결과가 같다. 통과한 판정을 PR에 알렸는지는 그 리뷰로 만든 댓글의 id로 가린다(`FindingsReporter.isVerdictTold`). 설정만 바뀌었으면 다시 알리지 않는다.

설정 화면은 자기가 본 `version`(`seen`)을 함께 보낸다. 그사이 바뀌었으면 지금보다 더 맡기는 저장은 거절하고, 덜 맡기는 저장은 받는다(`AutoMergeWriter.chooseMode`). 서버가 멈춘 병합을 옛 화면이 다시 켜지 않고, 멈추는 것은 언제나 되게 하려는 것이다.

병합해도 되는지는 `AutoMergeJudge`가 읽기만 하며 본다. "판정하고 병합"으로 바꾸기 전의 미리보기(`AutoMergePreviewer`)도 이것을 같은 차례로 부르고, 합치거나 리뷰하거나 병합할 자리에서 멈춘다. 병합을 막는 조건은 `AutoMergeJudge`에만 더한다. 그래야 미리 본 것과 바꾼 뒤가 어긋나지 않는다. 미리보기는 아래의 3을 보지 않는다. 차례를 기다리는 것일 뿐이다. 한 번에 10개까지, 읽은 지 오래된 것부터 GitHub에서 읽는다. 결과는 memory에 두고, 이번에 읽지 못한 PR에만 5분까지 쓴다.

| 순서 | 보는 것 | 어긋나면 |
| --- | --- | --- |
| 1 | 초안, 기준 branch, 충돌, CI, 목표의 상태(`findUnready`) | 리뷰하지 않고 넘기거나 기다린다 |
| 2 | 사람이 병합할 PR인지(`findManual`). 판정만 하는 PR, CI가 없는 PR, 저장소의 보호 규칙, 사람만 풀 수 있는 파일의 규칙(`AutoMergeRules.findBlocker`), 사람의 commit과 의견, 자동 병합 범위를 벗어난 파일 | 3, 4, 5, 8을 하지 않는다. 6과 7의 리뷰를 마치면 판정과 이유를 적어 넘긴다 |
| 3 | 이 프로젝트에서 먼저 병합하려는 PR(`ACTIVE`)이 있는지 | 기다린다. 기다리는 동안 PR과 규칙이 그대로면 2의 파일과 댓글을 다시 읽지 않는다 |
| 4 | 기준 branch보다 뒤처졌는지 | GitHub에 합치게 하고 새 commit의 CI를 기다린다. 10분이 지나도 합쳐지지 않으면 넘긴다 |
| 5 | 기준 branch의 CI | 끝나거나 고쳐질 때까지 기다린다 |
| 6 | 지금 commit의 리뷰 | 없으면 `FixCause.MergeReview`로 시작한다. 리뷰어를 띄우기 전에 서버가 검증한다. 리뷰어가 넘겼으면 넘긴다. 고칠 것만 있으면(`RETURNED`) `FixCause.Findings`로 한 번 고친다. 고치면 commit이 바뀌므로 4보다 먼저 시작한다. 끝내지 못했으면 5분 뒤 한 번 더 하고, 또 그러면 넘긴다. 서버가 기준 branch를 합치거나 충돌을 풀어 commit이 바뀌어도 이어 센다. 통과했어도 등급이 T3이나 T4거나 자동 병합 범위를 벗어났으면 넘긴다([아래](#등급과-심층-리뷰)) |
| 7 | 심층 리뷰로 풀 수 있는 규칙(`AutoMergeRules.findDoubt`) | 심층 리뷰를 6처럼 한 번 더 한다. 이미 한 결과는 4보다 먼저 본다. 규칙에 어긋나 사람이 병합할 PR은 하지 않는다. 판정만 하는 PR은 크기나 테스트 때문에 걸린 것이면 한다 |
| 8 | 병합 | GitHub가 거절하면 넘긴다. commit이 바뀌었으면 처음부터 다시 본다 |

"판정하고 병합" 대상에서 넘긴 PR은 최종 결정권자(`DecisionMakers`)가 GitHub에서 Approve하면 이어서 병합한다. 넘긴 이유마다 승인으로 풀리는 범위(`ApprovalScope`)가 있고, 풀리는지는 `MergeCandidate.isSettled`가 본다.

| `ApprovalScope` | 이유 | 받는 Approve |
| --- | --- | --- |
| `ANYTIME` | 자동 병합 범위, 등급, 보호 경로, 사람의 commit과 병합, 남은 의견과 Request changes | 지금의 변경에 한 것이면 언제 한 것이든. 의견은 Approve보다 먼저 쓴 것만 풀린다 |
| `AFTER_NOTICE` | 리뷰어가 넘겼거나 지적한 것, 끝내지 못한 리뷰, 리뷰할 수 없는 것, CI가 없는 것 | 그 이유를 적은 서버의 댓글이 달린 뒤에 한 것만. PR만 보아서는 알기 어렵다 |
| `NONE` | 충돌, CI 실패, 초안, 보호 규칙처럼 먼저 풀어야 하는 것 | 없다 |

- `MergeApprovalReader`가 GitHub에서 읽는다. 리뷰한 commit(`commit_id`)이 지금의 commit이거나, 그 뒤에 기준 branch를 합치기만 했을 때(`BaseMerges.isOnlyBase`)만 유효하다. 이것은 외부 PR과 함께 `ReviewedChanges`가 가린다. commit을 받지 못하면 승인이 없는 것으로 보지 않고, 이유를 적고 다음에 다시 본다(`CommitUnreadableException`). 넘긴 이유마다 다시 읽지 않도록 PR 하나를 한 번 볼 때 한 번만 읽는다.
- 모든 검사를 지나면 병합하기 전에 `AutoMerger.accept`가 승인한 것을 `Inquiry`(질문과 답)로 적고 `auto_merge.inquiry_id`에 둔다. 외부 PR과 같은 기록이라 병합 승인자, 롤백 PR(`MergeWatcher`), 화면이 함께 쓴다. 적은 뒤에 기준 branch를 합치면 CI만 다시 본다. 리뷰를 다시 하면 승인한 것을 또 넘길 수 있다. 적어 둔 승인을 취소했거나, 변경이 달라졌거나, 결정권자가 바뀌었으면 `inquiry_id`를 지우고 처음부터 본다. 남겨 두면 그사이 리뷰어가 적은 문제를 앞의 승인으로 지나칠 수 있다.
- 유효한 Approve가 있으면 PR의 앞 commit이 지금과 같은 변경인지 GitHub에 물어(`MergeApproval.isSameChange`), 같으면 그 commit의 리뷰를 지금 commit의 리뷰로 친다. 통과한 것뿐 아니라 넘긴 것, 지적한 것, 끝내지 못한 것, 심층 리뷰도 마찬가지다. 사람이 기준 branch를 합쳤을 때 다시 리뷰하지 않는다.
- 넘기며 알린 것(`auto_merge.notified`)에는 commit, Approve할 사람, 받지 않은 Approve, 이유를 적는다(`AutoMergeState.noticeOf`). 하나라도 달라지면 다시 알린다. 화면도 이것을 보고 Approve로 정할 수 있는지 안내한다(`awaitsApproval`).
- 고치기나 리뷰가 실패했거나 취소된 작업(`FAILED`, `CANCELED`)은 지금의 변경에 유효한 Approve가 있을 때만 이어서 본다(`AutoMergeJudge.isTakenUp`). 사람이 취소했거나 그만두기로 한 것(`auto_merge.closed_at`)은 그 뒤에 한 Approve만 친다. 없으면 넘긴 것으로 적어, PR이 그대로인 동안 GitHub에 다시 묻지 않는다. 이어서 리뷰하면 작업은 `PR_OPENED`로 돌아오므로, 그사이 Approve를 취소한 것은 고치기 기록에서 찾는다(`findStop`). 이렇게 멈춘 일(`findStopped`)이 사람이 시킨 것이면 그 말은 끝나지 않은 의견으로 남는다. Approve한 뒤에 더 시킨 일이 실패했는데 그 일 없이 병합하지 않는다. CI 고치기는 `PR_OPENED`에서만 하므로, 이어서 리뷰를 마치기 전의 CI 실패는 사람에게 넘긴다.
- 이 기록은 그 변경만 승인한 것이라 리뷰어와 코드를 고칠 agent에 넘기지 않는다(`DecisionWriter`, `TaskInquirer`).
- 유효한 Approve가 있으면 심층 리뷰를 새로 시작하지 않는다. 사람에게 넘기기 전에 하는 것이다. 이미 시작했으면 그 결과까지 본다. 리뷰어가 고칠 것을 적어도 스스로 고치지 않고 넘긴다. 고치면 최종 결정권자가 보지 않은 코드가 된다.
- Request changes는 그것을 보고 고친 commit을 더했을 때(`PUSHED`)만 끝난 것으로 본다. 답만 했으면 남아서 병합을 막는다.

판정은 리뷰가 끝난 뒤 열린 PR을 다시 볼 때 알립니다(`AutoMerger`, `OutsidePullRequestReviewer`). 그사이에 사람이 병합하면 `PullRequestTracker`가 그 PR을 더 보지 않으므로, 리뷰 결과는 `LateVerdictReporter`가 따로 남깁니다([#444](https://github.com/tlswltjq/spring-ade/issues/444)).

- 하루 안에 병합된 PR 가운데 병합 전 리뷰가 있는 것을 1분마다 찾습니다(`PullRequestRepository.findMergedAfterReview`). 병합을 알아챈 시점과 리뷰가 끝난 시점 중 늦은 쪽에 남기므로, 리뷰하는 도중에 병합된 PR도 처리합니다. 작업이 리뷰 중이면 끝날 때까지 기다립니다.
- 판정까지 적은 마지막 리뷰만 남깁니다. 취소했거나 완료하지 못한 리뷰는 제외합니다. 그 뒤에 시작한 리뷰를 완료하지 못했으면 댓글에 그 사실을 함께 적습니다.
- 이미 알린 리뷰인지는 두 가지로 확인합니다. 판정을 알리는 경로마다 댓글의 id를 만드는 방식이 다르고 id를 정하지 않는 경로도 있어, 댓글의 id로는 구분할 수 없기 때문입니다.
  - 병합 여부를 물으면서 보여 준 리뷰는 질문의 기록(`inquiry.told`)으로 확인합니다. 질문 댓글은 여러 리뷰를 이어 붙이고 길면 잘라 적으므로 내용으로는 찾지 못할 수 있습니다. 댓글 없이 승인만 기록한 질문은 알린 것으로 보지 않습니다.
  - 그 밖의 경로는 댓글의 내용으로 확인합니다. 리뷰가 끝난 뒤 그 PR에 등록한 댓글(`reply`) 가운데 리뷰 내용의 앞부분(2,000자까지)을 담은 것이 있으면 알린 것으로 봅니다. CI 취소나 병합 실패처럼 다른 이유로 사람에게 넘기면서 리뷰 내용을 적지 않은 댓글은 알린 것으로 보지 않습니다.
- 다음 경우에는 남기지 않습니다.
  - ADE가 병합한 PR(`auto_merge.status`가 `MERGED`)입니다. 사람이 리뷰 결과를 보기 전에 병합한 경우가 아닙니다.
  - 지금 "리뷰하지 않음"인 프로젝트입니다. 하루 안에 리뷰를 다시 켜면 그때 남깁니다. 설정을 저장한 시각은 기준으로 삼지 않습니다. 자동 병합을 중단할 때 서버도 그 시각을 바꾸므로, 기준으로 삼으면 그전에 병합된 PR의 리뷰 결과를 잃습니다.
  - 리뷰가 끝난 뒤에 백업에서 복구한 서버입니다. 복구한 DB에는 백업 이후에 등록한 댓글이 없어 이미 알렸는지 확인할 수 없습니다.
- 댓글은 `Reply.once`로 리뷰마다 한 번만 등록합니다. 글은 `VerdictWriter.afterMerge`에 있습니다. PR 하나를 처리하다 실패해도 나머지 PR은 계속 처리하고, 다음 주기에 다시 시도합니다.

스스로 병합한 뒤는 `MergeWatcher`가 맡는다. `TrackPullRequests`가 PR을 보기 전에 부른다. 사람이 병합한 PR은 [`BaseCiWatcher`](#병합한-뒤의-ci)가 보고, 적기만 한다.

| `after_status` | 언제 | 하는 일 |
| --- | --- | --- |
| `WATCHING` | 병합했다 | 병합한 commit의 CI를 1분마다 읽는다 |
| `PASSED` | CI가 통과했고 10분이 지났다 | 없다 |
| `FAILED` | CI가 실패했다 | 한 트랜잭션에서 `mode`를 `REVIEW`로 내리고 이유를 적는다. PR은 계속 리뷰한다. 그다음 롤백 PR을 연다 |
| `UNKNOWN` | CI가 30분 안에 시작하지 않았거나, 취소됐거나, 하루가 지나도 끝나지 않는다 | 없다 |

- 롤백 PR을 열면 멈춘 이유에 그 번호를 더한다. 할 일과 자동 병합의 화면이 이 이유를 그대로 보여 준다. Goal이 이미 물어 둔 질문이면 새로 묻지 않고 화면의 배경과 추천만 고친다. GitHub의 댓글은 그대로다.
- Goal은 병합된 이슈를 끝난 것으로 세고 다음 회차에서 코드를 다시 본다. 나누는 agent에게 롤백 PR과 CI가 실패한 까닭을 알려, 되돌린 일을 그대로 다시 내지 않게 한다(`GoalPlanPromptWriter`).
- 멈추는 것이 되돌리는 것보다 먼저다. GitHub에 닿지 않아도 다음 것을 병합하지 않는다. 롤백 PR의 주소나 만들지 못한 이유를 저장할 때까지 다시 한다. 하지 못했으면 10분 뒤로 미뤄(`next_check_at`) 다른 것을 막지 않고, 하루 동안 하지 못하면 그만둔다.
- 되돌리는 branch의 이름은 `ade/revert-<작업 id>`로 정해져 있다. PR을 연 뒤 저장하기 전에 멈췄으면 그 branch의 PR을 찾아 하나만 연다.
- 되돌린 commit은 `GitRevertBranches`가 clone 안에서 `git merge-tree`로 만든다. 병합한 commit에서 그 첫 부모로 가는 변경을 지금의 기준 branch에 합친 것이라 `git revert`와 같다. 작업 공간이 필요 없고, 저장소의 코드나 hook을 실행하지 않는다.
- 기준 branch의 CI가 도는 중이거나 실패해 있거나, 방금 병합한 것의 CI가 아직 시작하지 않았으면 다음 PR을 병합하지 않는다. 실패가 어느 PR의 것인지 가리기 위해서다. CI가 취소됐거나 10분보다 늦게 시작하면 가리지 못할 수 있다.
- 기준 branch의 CI는 그 branch에 push해 돈 것만 본다(`CiRuns.readPushStatus`). 예약이나 댓글로 도는 workflow도 기준 branch의 마지막 commit에 기록된다.

- 분할 리뷰는 같은 커밋과 작업 공간에서 지정된 리뷰어를 여러 번 실행합니다. 파일 이름으로 구현과 테스트를 가까이 배치하고 파일 단위로 묶습니다. 각 호출에 전체 파일 목록, 담당 변경 내용, 이전 리뷰와 검사 결과를 전달합니다. 종합 리뷰에서는 전체 파일 목록과 묶음별 보고서를 주고 저장소에서 의존 관계를 확인하게 합니다. 서버는 가장 높은 등급을 유지하고 담당자 확인, 수정 요청, 통과 순으로 판정을 적용합니다. 사용량은 모델별로 합산합니다. 중간에 비용을 확인하지 못하면 다음 호출을 중단합니다.
- 서버는 묶음별 항목에 번호를 붙이고 종합 리뷰에 같은 지적의 번호를 함께 적도록 요청합니다. 같은 절에서 인용한 항목의 근거를 합치고, 인용하지 않은 항목은 해당 절에 복원합니다. 판정과 등급은 이 과정과 독립적으로 계산합니다. 실행 기록의 `review_parts`에는 묶음별 원문을, `final_response`에는 PR에 전달할 종합 결과를 저장합니다.
- 리뷰는 고치기와 같은 줄, 예약, 취소, 복구를 쓴다. 다른 것은 다섯이다. agent를 띄우기 전에 검증하고(아래), 에이전트가 규칙에 적은 것이고(`AgentReader.findForTask`), prompt는 `MergeReviewPromptWriter`가 쓰고, 끝난 답은 검증하거나 push하지 않고 `MergeReviewRecorder`가 읽고, 실패해도 작업을 `FAILED`로 두지 않는다(`TaskMover`).
- 리뷰어에게는 테스트를 실행할 권한을 주지 않는다. PR의 코드가 리뷰어와 같은 container에서 같은 사용자로 돌면, 리뷰어의 process나 읽을 파일을 바꿔 답을 지어낼 수 있다. 대신 `ReviewVerifier`가 리뷰할 commit을 검증 container에서 실행해 출력까지 prompt에 넣고, 작업 공간을 새로 만든 뒤 리뷰어를 띄운다. 바뀐 파일만 치우면 git이 알려 주지 않는 것(폴더 안의 `.git` 등)이 남아, 거기 적힌 명령이 리뷰어의 container에서 돌 수 있다. 실패하면 리뷰어를 띄우지 않는다. push하기 전에 통과한 것도 다시 한다. push한 commit에는 그 검증이 바꾼 파일까지 들어 있다. 검증하는 동안 리뷰어가 쓸 자원의 자리는 쥐고 있다.
- 끝내지 못한 리뷰(`TaskFix.isReviewUnfinished`)는 한 번만 더 한다(`AutoMergeJudge.findReview`). 마지막으로 PR의 코드를 고친 뒤(`afterLastChange`)의 것을 리뷰어마다 센다. 서버가 기준 branch를 합치거나 충돌을 풀어 commit이 바뀌어도 이어 센다. 새로 세면 거듭 실패하던 PR이 한 번 통과했을 때 병합된다. 같은 까닭으로 사이에 통과한 리뷰가 있어도 새로 세지 않는다. 사람이 commit을 더했으면 그 commit의 것만 센다. 새 코드를 한 번도 리뷰하지 않고 Approve만으로 병합하지 않기 위해서다. 테스트가 가끔 실패하거나 agent가 답하지 않은 것은 commit의 잘못이 아닐 수 있다. 기다리는 동안 차례는 다른 PR에 내준다. 금액의 상한, 설정, 막힌 프로젝트, 거듭 끊긴 실행이면 다시 하지 않는다. 이것은 `TaskMover`가 정해 `report`의 처음에 적는다. 다시 할 수 있다는 표시(`FixResult.REVIEW_REPEATABLE`)가 있는 것만 다시 하므로, 표시가 없는 옛 기록은 사람에게 넘긴 채로 둔다. 앞의 리뷰가 검증에서 실패했으면 이번에 통과했어도 그 기록을 리뷰어에게 넘긴다. PR이 가끔 실패하는 코드를 만들었을 수 있다. 리뷰어가 넘기거나 지적한 것은 그 commit의 것이면 언제 것이든 그대로 친다. 고친 뒤에 사람이 앞의 commit으로 되돌려도 다시 묻지 않는다. 통과시킨 것은 그 뒤에 코드를 고치거나, 다른 리뷰가 넘기거나 지적하거나, 사람이 댓글로 시킨 적이 없을 때만 친다. commit이 바뀌거나 사람이 리뷰할 에이전트를 바꾸면 새로 리뷰하되, 앞에서 넘긴 이유와 실패한 검증을 그 뒤에 무엇이 바뀌었는지와 함께 리뷰어에게 넘긴다(`MergeReviewPromptWriter.writeEarlier`). `/ade`로 시켜 고친 뒤에도 넘긴다. 충돌만 풀게 했을 수 있다.
- PR의 CI는 그 commit에서 workflow와 event마다 마지막 실행을 본다(`CiRuns.readStatus`). 마지막 것이 건너뛰었으면 앞에서 정말 돈 것을 본다. 실행이 100개를 넘으면 다음 쪽까지 읽는다. push와 pull_request에 모두 도는 workflow가 앞의 실행을 취소하게 해 두었으면(`concurrency`), 같은 workflow의 뒤의 실행이 취소된 것을 대신한다. 이 둘이 아닌 event(손으로 돌린 것 등)는 대신하지 않는다. 뒤의 것도 취소됐거나 건너뛰었으면 넘긴다. 대신한 취소가 남아 있으면 GitHub가 `mergeable_state`를 `unstable`로 답할 수 있다. 이것을 통과로 보지는 않고, 30분 뒤에 할 일과 함께 넘긴다(`CiRuns.hasReplacedRun`). ADE는 CI를 다시 돌리지 않는다. App에 Actions를 쓸 권한이 없다. 사람이 GitHub에서 다시 돌려 통과하면 10분 안에 이어서 본다.
- 리뷰어가 쓸 도구는 `ReadOnlyAgentRegistrar.TOOLS`다. Claude Code는 읽기만 하는 git 명령을 스스로 허용하지만 container에서는 `.git`이 작업 공간 밖을 가리켜 그러지 않으므로, 쓸 것을 모두 적는다. 더하면 서버를 켤 때 이미 만든 에이전트에도 준다(`addMissingTools`). 사람이 도구를 고친 것은 빼고 준다.
- 통과한 것은 답의 마지막 줄이 정해 둔 글 그대로일 때뿐이다(`MergeVerdict`). 리뷰와 CI는 지금의 마지막 commit에서 한 것만 친다. 병합을 시킬 때도 그 commit을 함께 보내, 그사이 바뀌었으면 GitHub가 거절한다.
- 리뷰의 답은 셋이다(`MergeVerdict`). 고칠 것만 있으면 코드를 쓴 에이전트가 리뷰한 글을 받아 고친다. 고치지 않는 까닭은 `AutoMergeJudge.findUnfixable`이 정한다. 사람이 시켜 마지막으로 고친 뒤로 한 번뿐이고(`afterRequestedChange`), 그사이 다른 리뷰가 사람에게 넘긴 PR은 고치지 않는다. 리뷰한 뒤에 사람이 무엇이든 시켰으면 스스로 고치지 않는다. 바꾼 것 없이 끝난 말도 "병합하지 말고 기다려 줘"일 수 있다. 사람이 commit이나 의견을 남긴 PR도 고치지 않는다. 보호 경로의 파일이나 자동 병합 범위 때문에 넘길 PR은 고친 뒤에 넘긴다. 사람이 이미 지적받은 문제를 다시 찾지 않게 한다. 고칠 것이 없다고 끝나면 같은 commit이라 앞의 리뷰가 그대로 남아 넘어간다. 다음 리뷰어에게는 앞에서 지적한 것과 넘긴 이유, 실패한 검증을 넘기고, 고친 agent가 한 말은 넘기지 않는다. 사람이 댓글로 시켜 끝난 것과 질문에 답한 것은 `DecisionWriter`가 쓴 차례대로 모아, 리뷰어와 지적을 고칠 agent 둘 다에게 넘긴다. 모르면 사람이 시킨 것을 시키지 않은 변경으로 보고 되돌린다. 스스로 고치는 동안에는 댓글을 달지 않으므로, 그 뒤에 다른 까닭으로 넘기거나 다른 것을 고치다 실패하면 지적한 것과 고친 commit을 리뷰했는지를 함께 적는다. CI가 실패한 채 사람을 기다릴 때도 적는다. 같은 글은 PR에 한 번만 적는다(`FindingsReporter`). 사람이 작업을 취소했을 때는 적지 않는다. 화면에서 볼 수 있다.
- 옛 PR을 보고 정하지 않는다(`PullRequestTracker`). 서버가 commit을 막 더했는데 GitHub가 그전의 commit을 답하면 스스로 고치지도 병합하지도 않고 다음에 다시 본다. 사람이 시킨 것은 시작한다. 고칠 commit이 다르면 agent를 실행하기 전에 그만두고 새 commit에서 다시 한다. 5분이 지나도 그대로면 GitHub의 답을 믿는다. PR을 읽기 전에 하던 고치기가 읽는 사이에 끝났어도 병합의 걸음은 다음에 뗀다. 그대로 보면 이미 푼 충돌 때문에 사람에게 넘기고 Goal이 묻게 된다.
- 끈 뒤에는 하나도 병합하지 않는다. 규칙을 저장하는 것과 "규칙을 다시 보고 병합을 시키는 것"이 `AutoMergeLock`을 나눠 쓴다. 프로젝트를 멈추거나 막는 것은 이것을 쓰지 않는다. 바로 앞에서 다시 보지만, 이미 GitHub에 시킨 병합 하나는 끝날 수 있다.
- 병합을 시키기 전에 `MERGING`이라고 적는다. 답을 받지 못했거나 서버가 멈췄으면, 다음에 PR을 읽어 병합됐는지 보고 정한다. 그사이 규칙을 바꾸거나 목표를 멈추거나 GitHub가 거절하거나 다시 계산하느라 넘기거나 기다리게 되면, 처음 시킨 때부터 5분까지는 이 기록을 바꾸지 않고 기준 branch도 합치지 않는다. 바로 바꾸면 늦게 끝난 병합을 서버가 한 것으로 적지 못해 그 뒤의 CI를 보고 되돌리지 못하고, 그대로 두면 차례를 쥐어 다른 PR이 모두 기다린다. 30분 동안 답이 없으면 또 시키지 않고 넘긴다. 시킨 뒤에 넘기면 방금 시킨 것이 병합됐을 때 놓친다. 병합된 commit이 시킨 commit이 아니거나, 처음 시킨 지 한 시간이 지나 병합됐으면 사람이 병합한 것으로 본다(`AutoMerger.confirmMerged`).

### 등급과 심층 리뷰

병합 전 리뷰어는 판정과 함께 등급(`MergeGrade`)을 매긴다. 판정은 코드가 맞는지고, 등급은 그렇게 바꾸기로 하는 것을 누가 정할지다. 코드가 맞아도 T3과 T4는 사람이 정한다.

| 등급 | 뜻 | 통과하면 |
| --- | --- | --- |
| T1 | 설계 변경 없는 수정. 문서와 테스트, 동작이 그대로인 정리도 든다 | 자동 병합 범위에 들면 이어 간다 |
| T2 | 소규모 기능 추가. 있던 동작은 그대로다 | 자동 병합 범위가 "T1, T2까지"면 이어 간다 |
| T3 | 기존 사용 방식 변경 | 사람에게 넘기거나 최종 결정권자에게 묻는다 |
| T4 | 새로운 개념 도입 | T3과 같다 |

규칙에 걸린 PR은 까닭에 따라 둘로 나눈다. 두 까닭이 함께 있으면 심층 리뷰 없이 바로 사람에게 간다.

| 까닭 | 어떻게 푸나 |
| --- | --- |
| 보호 경로, 글로 볼 수 없는 내용, submodule, 이름에 숨은 글자, 리뷰에 넘길 수 없게 긴 변경(`findBlocker`) | 사람만 푼다. 심층 리뷰를 하지 않는다. 더 읽어도 알 수 없거나, 사람이 보기로 정한 것이다 |
| 파일이나 줄의 수, 지우거나 옮긴 테스트(`findDoubt`) | 첫 리뷰를 통과한 뒤 심층 리뷰까지 통과하면 병합한다 |

- 등급은 마지막 줄 바로 앞줄에 정해 둔 글(`GRADE: T1`)로 적은 것만 읽는다(`MergeVerdict`). 앞의 번호나 굵은 글씨, 뒤의 괄호는 봐주고, 여럿 적었으면 높은 쪽이다. 모양이 달라도 T3이나 T4라고 적었으면 그것으로 본다. 다시 물어 낮은 등급을 받지 않는다. 그래도 등급 없이 통과시켰으면 끝내지 못한 리뷰로 보고, 그 글을 다음 리뷰어에게 보이며 한 번 더 한다. `task_fix.grade`가 비어 있는 옛 통과도 치지 않고 다시 리뷰한다.
- 코드는 통과했지만 등급이 높은 리뷰는 `ESCALATED`로 적는다. `APPROVED`로 두면 사람이 PR에 묻기만 해도 다시 리뷰해, 이번에 낮은 등급이 나오면 사람 없이 병합된다. 리뷰어가 넘긴 것(`HELD`)처럼 그 commit에서는 다시 묻지 않고(`TaskFix.isReviewHeld`), 코드가 바뀌면 앞의 등급과 까닭을 다음 리뷰어에게 알린다. 등급이 높다고 넘긴 것은 그 등급까지 알고 하는 사람의 답으로 풀린다.
- 자동 병합 범위는 `AutoMergePolicy.scope`이고 ADE가 연 PR과 외부 PR에 함께 쓴다. 등급과 파일을 모두 본다(`AutoMergeRules.findOutOfScope`). 리뷰어가 코드를 바꾼 PR에 T1을 매겨도 "문서만"이면 병합하지 않는다. 무엇이 주석인지는 파일의 이름으로 알 수 없어, 주석만 바꾼 코드 파일도 문서로 보지 않는다.
- 범위를 벗어난 PR도 리뷰를 마친 뒤에 넘긴다. 사람이 리뷰한 글을 보고 정하게 하고, 고칠 것이 있으면 먼저 고치게 하려는 것이다. 사람이 읽을 PR이라 리뷰를 통과한 뒤에 심층 리뷰를 하거나 기준 branch를 다시 합치지는 않는다.
- 목표나 `ade` 라벨로 맡긴 일이어도 병합은 같은 기준으로 넘긴다. 일을 맡길 때는 코드가 어떻게 바뀔지 보지 못했다. 라벨을 붙인 사람이 본 등급(`issue_assignment.grade`)은 기록으로만 남긴다.
- 심층 리뷰도 `FixCause.MergeReview`다. 걸린 까닭(`deepFor`)이 있으면 심층 리뷰고, 예약과 취소와 복구, 검증, 비용의 상한이 첫 리뷰와 같다. 같은 리뷰어를 새로 띄우고, 앞의 리뷰를 보이며 놓친 것을 찾게 한다(`MergeReviewPromptWriter.writeDeep`). 고칠 것이나 넘길 까닭이 나오면 첫 리뷰에서 나온 것과 똑같이 한다. 등급도 새로 매기고, 마지막에 통과시킨 리뷰의 것을 쓴다.
- 통과는 같은 깊이의 것만 치고, 넘기거나 지적한 것은 어느 쪽의 것이든 친다. 끝내지 못했으면 그 깊이만 한 번 더 하지만, 횟수는 첫 리뷰와 이어 센다. 따로 세면 가끔 실패하는 PR이 두 번 실패하고도 병합된다. commit이 바뀌면 첫 리뷰부터 다시 한다.
- 심층 리뷰를 시작한 commit은 규칙을 고쳐 크기에 걸리지 않게 되어도 심층 리뷰를 마쳐야 한다(`AutoMergeJudge.findDoubt`). 규칙을 올리면 심층 리뷰에서 넘긴 것이 사라지는 것을 막는다.
- 내용은 그대로 두고 이름만 바꾼 파일은 GitHub가 바뀐 내용을 주지 않아 글로 볼 수 없는 것에 든다. 테스트를 옮기기만 한 PR도 심층 리뷰로 풀리지 않고 사람에게 간다.
- 스스로 병합하는 기준을 정하는 파일(`*automerge*`, `*mergereview*`, `*mergegrade*`, `*verdict*`)과 agent가 나갈 수 있는 곳의 목록(`allowed-hosts*`)도 처음부터 보호 경로다. 이미 저장한 규칙에는 저절로 더해지지 않는다.

### 외부 PR

ADE의 작업이 열지 않은 PR이다. PR마다 `TaskKind.REVIEW`인 작업을 하나 붙여, 예약과 취소와 복구, 비용의 상한, 화면을 다른 작업과 함께 쓴다. 맡을지는 ADE가 연 PR과 함께 `ReviewMode`로 정한다. 진행은 `auto_merge`에 적는다.

```mermaid
flowchart LR
    find[OutsidePullRequestFinder가 작업을 붙인다] --> ci{마지막 commit의 CI}
    ci -->|통과, 30분 동안 없음| review[리뷰어가 읽기만 하고 등급을 매긴다]
    review -->|크기 같은 규칙에만 걸렸다| deep[심층 리뷰를 한 번 더 한다]
    deep --> comment
    ci -->|실패, 충돌, 초안| author[올린 쪽을 기다린다]
    review --> comment[판정과 이유를 댓글로 단다]
    comment -->|수정 필요| author
    comment -->|수정 필요, 그래도 Approve| merge
    comment -->|판정만| person[사람이 병합한다]
    comment -->|병합까지, 모두 통과| merge[차례가 되면 병합한다]
    review -->|병합까지, 사람이 정할 것이 있다| ask[최종 결정권자에게 PR에서 묻는다]
    ask -->|1, Approve| merge
    ask -->|2, Request changes| author
    ask -->|글| review
    merge -->|그사이 새 의견| review
    author -->|push| ci
    person -->|/ade| review
```

- 처음부터 `PR_OPENED`이고 `issue_number`는 PR의 번호다. GitHub는 이슈와 PR에 번호를 함께 매겨 겹치지 않는다. 맡은 에이전트는 없다. 하는 일은 `FixCause.MergeReview`뿐이다.
- 판정은 `OutsidePullRequestReviewer`가 한 번에 한 걸음씩 한다. `AutoMerger`는 이 작업을 보지 않는다. 고치기를 시작하는 것(`CiFixStarter`, `ConflictFixStarter`, `ReviewFixStarter`)도 부르지 않는다(`PullRequestTracker.trackOutside`).
- PR의 코드는 검증 container에서도 실행하지 않는다(`ReviewVerifier.skipOutside`). 남이 쓴 build script가 서버의 network와 디스크를 쓰지 못하게 하려는 것이다. 대신 리뷰어에게 CI의 결과만 있고 출력은 없다고 알린다.
- branch의 이름을 서버가 정하지 않으므로 `refs/pull/<번호>/head`를 받아 리뷰한다. 작업 공간을 치울 때 받은 ref도 지운다.
- `auto_merge.notified`에는 댓글로 알린 것을 적는다. 같은 commit에서 CI를 다시 돌리면 지워졌다가 돌아오므로, 댓글은 `Reply.once`로 한 번만 단다. 리뷰의 번호는 백업에서 되살리면 되감기므로 만든 때를 함께 적어 가린다.
- 프로젝트의 기준 branch가 바뀌면 PR을 다음에 읽을 때 작업의 것(`task.base_branch`)도 바꾼다(`followBase`). 다른 작업의 기준 branch는 접수한 뒤 바뀌지 않는다. 리뷰마다 견준 기준 branch를 적어 두고(`task_fix.base_branch`), 지금의 것과 다른 리뷰의 판정은 쓰지 않는다. 되돌아와도 그전의 판정을 다시 쓰지 않는다. 작업의 것만 보면, 기준 branch를 바꾼 뒤의 리뷰를 그만뒀을 때 옛 판정이 새 기준 branch의 것으로 남는다.
- `PullRequestTracker`는 ADE가 연 PR을 먼저 읽고 남는 자리에서 외부 PR을 읽는다. 외부 PR이 많아도 ADE의 고치기와 병합이 늦어지지 않는다.
- PR을 올린 쪽의 `/ade`는 이름이 PR의 `user`와 같으면 듣는다. 저장소에 쓸 수 있어야 PR을 올릴 수 있지만, bot은 권한이 있어도 GitHub가 관계를 `NONE`으로 답한다. 운영자의 말(`RequestPolicy`)이 아니면 비용의 상한을 새로 세지 않는다. 서로 답하는 bot 둘이 끝없이 돈을 쓰는 것을 막는다. 운영자의 계정으로 일하는 AI는 운영자와 가릴 수 없어 막지 못한다.
- 병합까지 맡았으면(`ReviewMode.MERGE`이고 `goal_only`가 아니다) 판정한 뒤의 일을 `OutsidePullRequestMerger`가 정한다. 병합하거나(`MergeSender`), 결정권자에게 묻는다. `AutoMerger`와 같은 차례와 잠금을 나눠 써서 한 프로젝트에서는 누가 연 PR이든 하나씩 병합한다. 병합한 뒤의 CI와 되돌리기도 `MergeWatcher`가 함께 본다. 실패하면 `mode`를 `REVIEW`로 내린다. 여럿이 차례를 기다리면 지금의 commit을 먼저 본 것부터 읽어, PR이 이어서 들어와도 먼저 온 것이 밀리지 않게 한다(`AutoMergeRepository.findOutsideLine`). 열린 PR이 한 번에 읽는 수(20개)보다 많으면 그 안에서만 그렇다.
- 묻는 것은 `Inquiry`다. 답할 사람(`inquiry.decider`)을 적어 두고 GitHub에서는 그 사람의 답만 받는다(`IssueRequestSubmitter`). 답의 뜻은 `MergeDecision`이 읽는다. 물은 변경에서만 쓰도록 질문의 번호를 `auto_merge.inquiry_id`에 둔다.
- GitHub의 리뷰로도 답한다. `OutsideTalkReader`가 결정권자와 운영자의 Approve와 Request changes를 답(`SentAnswer`)으로 읽고, `OutsidePullRequestReviewer.save`가 열린 질문에 적는다. 댓글의 답은 `IssueRequestSubmitter`가 받지만 리뷰는 여기서 받는다. 저장소의 댓글을 한 번에 읽는 목록에는 리뷰가 없고, 리뷰한 commit이 지금의 변경인지 가려야 하기 때문이다.
- 묻기 전에 한 Approve는 물을 것을 모두 알고 한 것일 때만 받는다(`OutsideApprovalJudge.isInformed`). 규칙과 등급처럼 PR만 보고 알 수 있는 것은 안 것으로 치고, 리뷰어의 판정과 다른 사람의 거절, CI가 없는 것은 Approve하기 전에 알렸는지 본다. 받으면 질문과 답을 함께 적고(`InquiryDesk.record`) 무엇을 승인으로 처리했는지 알린다. Approve한 뒤에 결정권자나 운영자가 쓴 말이 있으면 받지 않고 묻는다(`OutsideTalk.findUnheard`). 받지 않은 Approve는 까닭을 적어 새로 묻고, 어느 Approve를 알렸는지 `inquiry.told`에 남겨 되풀이하지 않는다. 이 PR을 맡기 전이나, 닫았다가 다시 열거나 백업에서 되살리거나 프로젝트의 병합 설정을 바꾸기 전에 한 것은 쓰지 않는다(`findAge`). 받지 않는다고 묻는 댓글이나 "수정 필요" 판정에 적은 것도, 막던 이유가 나중에 사라졌다고 받지 않는다. 다시 정해 달라고 했기 때문이다. "수정 필요"로 돌려보낸 PR에서는 이런 것으로 결정권자를 다시 부르지도 않는다. 다만 Approve하면 병합한다고 적은 판정(`VerdictWriter.OVERRIDE`)을 보고 한 것이면, 병합하기 전에 설정을 바꿔 받을 수 없게 됐어도 까닭을 적어 묻는다.
- Request changes는 묻기 전에도 받는다(`OutsidePullRequestReviewer.reject`). 물은 적이 없어도 질문과 답으로 적는다. 적지 않으면 결정권자를 바꾸거나 리뷰를 취소했을 때 거절한 것이 사라진다. 리뷰하지 않고 새 commit을 기다린다. 새 commit이 통과해도 앞의 거절을 알리며 묻는다. 결정할 수 없는 사람의 리뷰는 글만 의견으로 본다. 다만 프로젝트의 병합 설정을 바꾸기 전에 저장소 권한이 있는 사람이 남긴 Request changes가 그 사람의 마지막 결정이면, 그때의 결정권자가 거절한 것으로 본다(`OutsideTalkReader.wasDecider`). 누가 결정권자였는지는 남지 않는다. 지금의 결정권자가 한 거절이 아니므로 바로 돌려보내지 않는다. 리뷰하고, 통과하면 알리며 묻는다.
- 답으로 받은 리뷰를 취소(Dismiss)하면 다시 묻는다. PR을 올린 쪽도 다른 사람의 리뷰를 취소할 수 있어, 거절한 리뷰를 취소했다고 없던 일로 하지 않는다.
- 기준 branch를 합치기만 한 commit은 같은 변경으로 보고 리뷰와 답을 이어 쓴다. commit의 제목이나 만든 사람은 누구나 꾸밀 수 있어 믿지 않는다. clone에서 `git merge-tree`로 다시 합쳐 tree가 같은지 견준다(`GitBaseMerges`). 아무것도 바꾸지 않은 commit과, 부모와 tree가 그대로인 commit(`git commit --amend`)도 같은 변경이다. 빈 commit으로 다시 리뷰받아 사람이 정할 것을 비켜 가지 못하게 한다. 병합을 시키기 바로 전에도 한 번 더 견준다. 그사이 기준 branch를 되돌려 썼으면 합친 것이 더는 기준 branch의 코드가 아니다.
- 등급과 심층 리뷰는 ADE가 연 PR과 같다. 규칙에 맞는지는 `OutsidePullRequestReviewer.approve`가 `AutoMergeRules`와 `AutoMergeJudge`를 불러 본다. "판정만"이어도 심층 리뷰까지 한 뒤 한 번만 알린다. 병합한다고 답한 변경은 등급과 크기까지 정한 것이라, 그 뒤에 새 의견이 달려 다시 리뷰해도 심층 리뷰를 하거나 같은 등급으로 또 묻지 않는다. 같은 변경에서 같거나 높은 등급을 매긴 리뷰를 알린 질문이면 그 등급을 아는 것이다(`OutsideReviews.findSameGrade`). 그 뒤에 결정권자나 운영자가 다르게 답하거나 `/ade`로 다시 보게 했으면 앞의 답은 더 쓰지 않는다(`OutsideTalk.isApproval`). 물을 때 알린 것보다 높은 등급이 나오면 다시 묻는다. 고칠 것과 함께 높은 등급을 매긴 것도 넘긴 것으로 친다. 고칠 것을 적은 댓글은 올린 쪽에 한 말이라, 그 뒤에 운영자가 `/ade`로 시킨 것만으로는 그 등급을 정한 것이 아니다.
- 올린 쪽의 말만으로는 사람이 정할 것이 풀리지 않는다. 리뷰어가 넘기거나 높은 등급을 매긴 뒤에 올린 쪽이 `/ade`로 다시 시켜 통과했어도, 그 리뷰를 알린 질문에 답이 없고, 그 질문이 열려 있는 동안 운영자가 시킨 것도 없으면 묻는다(`OutsidePullRequestReviewer.findUndecidedHolds`). 다른 것을 물은 질문의 답이나, 질문을 거둔 뒤에 다른 판정을 두고 시킨 것은 치지 않는다. 병합하지 않는다는 답은 그 뒤에 누군가 병합한다고 답할 때까지 남는다. 새 commit을 push하면 앞에서 넘긴 까닭이 풀렸는지는 리뷰어가 정한다. 글로 답한 것은 그 뒤에 시작한 리뷰가 읽어야 쓴 것이다. 넘기기 전에 리뷰를 그만뒀으면 다시 시작하고, 리뷰할 수 없어 다시 물으면 읽지 못한 말을 질문에 적는다(`OutsideTalk.findWordsAfter`).
- 질문마다 처음 온 답만 받으므로, 결정권자나 운영자가 쓰고도 받지 않은 답이 생긴다. 거둔 질문에 답했거나, 마음이 바뀌었거나, 번호를 틀렸거나 적지 않은 것이다. 뜻이 "병합한다"가 아니면 거절로 보고(`OutsideTalk.refusals`), 쓴 사람이 스스로 다시 정하거나 누구든 그 말을 듣고 병합한다고 정할 때까지 하나하나 남긴다. PR에서 답한 사람은 그 앞의 댓글을 본 것이고, 화면에서 답한 사람은 질문에 적은 것만 들은 것이다. 그래서 물을 때 남은 거절을 모두 적고 `inquiry.told`에 남긴다. 알린 뒤에 고친 말은 다시 알린다. 결정권자를 바꿔도 앞 사람의 거절은 남는다. 거절을 듣고 글로 답한 것은 병합한다고 정한 것이 아니다. `/ade 2 까닭`은 시킨 것으로도 거절로도 읽는다. 리뷰어에게 넘기고, 통과해도 묻는다. 받은 답 뒤에 다른 답을 쓰면 다시 묻는다(`OutsideTalk.changed`). 다른 사람이 답의 모양으로 쓴 것은 새 의견으로 본다. 받은 답의 댓글은 주소(`inquiry.answer_url`)로 찾아, 고쳐서 뜻이 달라졌거나 지웠으면 다시 묻는다(`OutsideTalk.isAnswerEdited`).
- 결정권자나 운영자가 답이 아니라 말로 쓴 것(`/ade` 없는 댓글, `/ade`로 시킨 것)도, 병합한다고 정한 사람이 듣지 못했으면 옮겨 적고 다시 묻는다(`OutsideTalk.findUnheard`). 전에는 리뷰어에게 넘겼는데, 리뷰어가 앞의 "병합한다"는 답을 따르느라 "병합하지 마세요"를 보고도 통과시켰다. 거절처럼 하나하나 남아, 그 말을 알린 질문에 누군가 1번으로 답하거나, 그 뒤에 PR에서 1번으로 답하거나, 쓴 사람이 다시 답해야 풀린다. 병합한다는 답이 없었으면 리뷰어가 읽은 것으로 충분하다. 다른 사람의 말은 리뷰어가 읽고, 통과하면 묻지 않는다.
- 화면에서 답한 사람은 질문만 본 것으로 친다. 리뷰하는 동안 달린 말은 묻기 전의 것이어도 읽은 사람이 없다. 그래서 결정권자의 것은 질문에 함께 적고(`OutsideTalk.findUntold`), 다른 사람의 것은 답을 받은 뒤 다시 리뷰한다(`OutsideTalk.findHeardUntil`). 리뷰를 끝내지 못했다고 알린 뒤에 답했으면 읽지 못한 것을 알고 정한 것이라 또 리뷰하지 않는다.
- 병합한다는 답은 답한 사람이 들은 것에만 쓴다. 고칠 것을 적거나 넘긴 리뷰를 듣지 못했거나(`isSettledBy`), 규칙을 바꿔 새로 걸렸으면(`OutsidePullRequestMerger.findNews`) 다시 묻거나 돌려보낸다. 물으며 알린 것은 `inquiry.told`에 적어 두고 견준다. 어느 규칙에 어느 파일이 걸렸는지(`RuleProblem.keys`)와 어느 리뷰를 보였는지(`TaskFix.reviewKey`)다. 질문의 글에서 찾지 않는다. 글에는 리뷰어가 쓴 것이 들어 있고, 길면 잘리고, 바뀐 줄 수는 기준 branch를 합치기만 해도 달라진다.
- commit을 받지 못해 같은 변경인지 알 수 없으면 새 변경으로 보지 않는다. 받은 답과 앞의 commit을 그대로 두고, 까닭만 적어 다음에 다시 본다(`CommitUnreadableException`). 차례를 쥐고 있었으면 내준다.
- 바뀐 파일은 PR의 번호가 아니라 commit으로 읽는다(`PullRequests.findChanges`). 번호로 읽으면 읽는 사이에 push했다가 되돌린 것을 알아채지 못해, 다른 commit의 파일로 규칙을 본다. 병합도 본 commit일 때만 한다.
- PR의 설명은 올린 쪽이 자기 PR에 대해 하는 말이다. 리뷰어에게 근거로 쓰지 말라고 알리고, 리뷰를 통과시키라는 말이 있으면 넘기게 한다(`PullRequestStoryWriter`).
- 연결된 이슈가 있으면 이슈를 기준으로 리뷰한다(`MergeReviewPromptWriter`의 `OUTSIDE`). PR의 설명까지 기준으로 삼으면, 코드를 쓴 AI가 스스로 정한 것을 설명에 적기만 해도 사람에게 묻지 않고 통과한다. 연결된 이슈는 PR이 맡았다고 적은 것(`Closes`, `Part of`, `Refs`)뿐이다. 번호를 언급만 한 이슈까지 기준으로 삼으면, 참고로 적은 이슈의 완료 조건을 그 PR에 요구하게 된다. 이슈 밖에서 정한 것으로 보는 것은 질문의 답과, 정할 수 있는 사람(`DecisionMakers.mayDecide`)의 댓글뿐이다. 서버가 그 댓글의 제목 맨 앞에 표시를 붙인다. 댓글, 이슈, 다른 PR의 글은 code block으로 감싸고 제목에 들어가는 것은 한 줄로 만들어, 같은 모양의 제목을 적어도 표시가 되지 않게 한다. 이슈에 달린 댓글은 누가 썼든(저장소에 권한이 있는 사람만) 이슈에 적힌 것으로 본다. 정해진 내용을 이슈에 남겨 기준으로 삼기 때문이다(`INTENT.md`). 다만 답을 받지 못한 제안, 선택지, 초안은 정한 것으로 보지 않는다. 완료 조건은 사람이 쓰거나 승인하기 때문이다. PR을 올린 쪽이 그 사람의 계정이면 `/ade`로 시킨 것에만 붙인다. AI가 사람의 계정으로 PR을 열고 댓글로 설명하는 일이 흔하기 때문이다. `/ade`까지 쓰는 AI는 구분하지 못한다.

### 병합한 뒤의 CI

누가 병합했든 결과는 `pull_request`의 `after_status`에 있고 화면과 API는 이것만 읽는다. 값이 없으면 확인하지 않은 것이다. V42 전에 사람이 병합한 PR이 그렇고, 다시 보지 않는다.

- `PullRequestTracker`가 병합된 것을 처음 보면 `WATCHING`으로 적는다. 이미 적힌 것은 바꾸지 않는다. `MergeWatcher`가 먼저 끝까지 보았을 수 있다.
- 사람이 병합한 것은 `BaseCiWatcher`가 읽는다. 기다리는 시간은 `AfterMerge.of`에 있고 `MergeWatcher`와 함께 쓴다. 자동 병합의 규칙이나 GitHub를 바꾸는 코드는 넣지 않는다.
- 서버가 병합한 것은 `MergeWatcher`가 `auto_merge`와 같은 트랜잭션에서 함께 적는다.
- `FAILED`는 누가 병합했든 `BaseCiWatcher`가 10분마다 기준 branch의 마지막 commit을 본다. 통과했으면 같은 branch의 실패가 모두 풀린다(`after_recovered_at`). 병합한 지 일주일이 지나면 그만 보고(`after_next_check_at`이 없다) 실패로 남긴다.
- 이 column들은 `BaseCiRepository`만 쓴다. `PullRequestEntity`는 읽기만 해서, PR을 다시 읽어 적을 때 지우지 않는다.
- 할 일로 셀 때는 `PullRequestSql.BROKEN_BASE`를 쓴다. 기준 branch 하나가 깨진 것은 먼저 실패한 PR 하나로 센다.

### 사람에게 물을 때

물은 것은 `inquiry`에 있다. 작업(`InquirySubject.OfTask`)만이 아니라 여러 작업을 이끄는 지시(`Goal`)도 물을 수 있어 작업의 table에 두지 않았다. 묻고 답하는 것은 모두 `InquiryDesk`를 거친다.

- 작업의 agent는 마지막 응답에 정한 모양의 code block(` ```ade-question `)을 적어 묻는다. 언제 묻는지는 `PromptWriter`가 알려 준다. 읽는 것은 `AgentQuestion`이다. 여닫는 표시나 이름을 조금 다르게 적어도 찾되, 표시를 말하기만 한 것과 예로 든 것은 묻는 것이 아니다. 내용을 읽을 수 없으면 적은 그대로 묻는다. 버리면 정하지 않은 채로 PR이 열린다.
- 물은 시도는 `SUCCEEDED`이고 버린 것(`rejected`)이다. 답이 오면 그 결과를 push하지 않고 새 시도를 시작하고, 서버를 다시 켜도 작업 공간을 지우지 않는다. `TaskPreparer`가 그 작업 공간을 이어 쓰고, 질문과 답, 앞의 agent의 응답을 prompt에 넣는다(`TaskHistory.findAskedBefore`). 횟수를 다 써 묻지 못했거나 답하지 않고 취소한 것을 다시 맡겨도 이어받고, 답을 듣지 못했다고 알려 준다. 고친 것이 없으면 작업 공간을 바로 지운다.
- PR을 고칠 때, 그 PR을 만들며 받은 답은 배경으로만 넘긴다. 답은 바꿀 수 없으므로, 나중에 댓글로 시킨 말이 먼저다(`Consultation`).
- 열린 질문을 알리는 댓글은 하루가 지나도 그만두지 않고 단다(`ReplySender`). 달지 못하면 사람이 물은 줄 모른다.
- 묻는 쪽은 자기 일을 멈추는 트랜잭션 안에서 `ask`를 부른다. 작업이면 `RUNNING`에서 `ASKED`로 바꾸는 것과 한 트랜잭션이다. 이슈에 달 댓글(`reply`)도 여기서 적는다.
- `ASKED`는 worker가 꺼내지 않고, 시도가 끝난 뒤라 자원의 자리도 쥐지 않는다. 같은 범위의 작업을 새로 받지 않는 것은 `QUEUED`와 같다. 그래서 기한을 두지 않는다.
- 화면, API, 댓글의 답이 모두 `answer`로 온다. 작업을 잠그고 질문을 잠근 뒤 보므로, 함께 온 답 가운데 하나만 받는다. 답이 다 모이면 같은 트랜잭션에서 작업을 `QUEUED`로 돌린다. 지시가 물은 것이면 답만 적고, 이어 가는 것은 물은 쪽이 한다.
- 고른 선택지에 덧붙인 조건은 답의 글에 함께 적는다(`AnswerText`). 글 하나만 넘기면 되므로 prompt와 댓글이 조건을 빠뜨리지 않는다. 무엇을 골랐는지로 갈라지는 곳은 글이 아니라 고른 것(`GoalAnswer.chosen`)으로 견준다. 글로 견주면 조건을 덧붙인 "여기서 멈춘다"가 계속하라는 답이 된다. 멈추거나 끝내면 조건을 읽을 agent가 없으므로 따르지 않았다고 Goal의 `note`에 남긴다.
- 댓글이 답인지는 `InquiryRemark`가 글과 그 번호에 단 질문만 보고 정한다. 무엇이 먼저 기록됐는지는 보지 않는다. 그래서 `IssueRequestSubmitter`와 `ReviewFixStarter` 가운데 누가 먼저 읽어도, 질문이 이미 닫혔어도 답을 새로 시킨 것으로 보지 않는다. 질문은 댓글을 읽은 뒤에 읽는다.
- 답을 받는 것은 `IssueRequestSubmitter`다. 답이나 거절한 이유를 댓글을 처리한 것(`issue_request`)과 한 트랜잭션에서 적는다. 읽은 뒤에 다른 곳에서 먼저 답했으면 되돌리고 다시 읽어 받은 답을 알린다.
- `AutoMerger`는 받은 답을 남은 의견으로 세지 않는다. 받지 않은 다른 답은 의견이라 사람에게 넘긴다.
- 작업이 `ASKED`에서 취소나 실패로 끝나면 `TaskMover`가 열린 질문을 거두고(`WITHDRAWN`), 질문을 단 곳에 답하지 않아도 된다고 남긴다(`InquiryWithdrawer`). 답할 사람에게 끝난 일의 질문이 남지 않는다.

### needs-human 라벨

`NeedsHumanKeeper`가 1분마다 프로젝트마다 사람을 기다리는 이슈와 PR(`PersonWait`)을 DB에서 다시 계산해 라벨을 맞춘다. 기다리는 것은 GitHub에 단 열린 질문과 자동 병합이 `HELD`로 넘긴 PR이다. 답하거나 취소하는 쪽은 라벨을 신경 쓰지 않아도 된다. 질문이 닫히면 다음 차례에 라벨이 떨어진다.

- 라벨을 붙인 것은 `needs_human_label`에 적는다. 여기에 없는 라벨은 사람이 붙인 것이라 떼지 않고 답으로도 읽지 않는다. 사람이 먼저 붙여 둔 이슈에 질문하면 `by_person`으로 적어, 기다릴 것이 없어져도 떼지 않는다.
- 라벨이 없으면 누가 뗐는지 이슈의 이벤트에서 읽는다. 사람이 뗐으면 `LabelAnswerer`가 댓글을 읽어 답을 정하고(`WrittenAnswer`) `InquiryDesk.answer`로 보낸다. 이미 받은 답이 있으면 그것을 따른다. 뗀 기록 없이 라벨이 사라졌으면 기록이 늦은 것일 수 있어, 두 번 연속 그럴 때만 다시 붙인다.
- **뜻이 분명하지 않으면 저장하지 않고 다시 묻는다.** 받은 답은 바꿀 수 없고, 다시 묻는 것은 댓글 하나로 끝나기 때문이다. 댓글을 질문별로 나누는 것은 `AnswerPart`, 고른 번호와 덧붙인 말을 가르는 것은 `AnswerStatement`, 번호를 읽고 의심스러운 말을 찾는 것은 `ChosenOption`이다. 번호를 고른 뒤 쓴 글이 다른 선택지를 말하거나 고른 것을 물리면 받지 않는다. 모든 표현을 알아볼 수는 없으므로, 번호 말고 쓴 글은 늘 답에 함께 남긴다. 작업하는 agent에게는 덧붙인 말이 고른 선택지와 어긋나면 덧붙인 말을 따르고, 멈추라는 뜻이거나 알 수 없으면 다시 물으라고 시킨다(`PromptWriter`).
- 서버가 목표를 계속할지 물은 것(`GoalObstacle`)은 번호나 멈추라는 말로만 답한다. 글로 받으면 무슨 뜻이든 계속하라는 답이 된다. 나누는 agent가 물은 것도, 멈추라는 뜻일 수 있는 말에 다른 말이 섞여 있으면 받지 않는다. 멈춘 목표는 되돌릴 수 없고, 놓치면 멈추라는 목표를 계속한다. 그래서 넓게 찾고(`AnswerStatement.stopPhrase`), 어느 말 때문인지 알려 준다.
- 받지 않은 댓글을 다시 읽지 않게, 그때까지 읽은 때를 `read_until`에 적는다. 안 적으면 다른 질문이 먼저 끝났을 때 앞에서 거절한 "2"가 남은 질문의 답이 된다. 거절한 이유의 댓글은 라벨을 다시 붙이기 전에 저장하고, 같은 라벨 제거에는 한 번만 단다.
- 댓글이 없다고 보는 것은 새로 쓴 댓글이 정말 하나도 없을 때뿐이다. 다른 질문에만 답한 댓글이 있으면 답이 남았다고 먼저 알린다.
- 댓글 없이 라벨만 뗀 것은 그 사람이 직접 맡겠다는 뜻으로 본다. `IssueHandover`가 그 사람을 GitHub의 담당자로 지정하고, 질문을 취소하고, 질문한 작업을 `CANCELED`로 옮긴다. 담당자가 있는 이슈는 ADE가 시작하지 않는다는 기존 할당 규칙(`OpenIssue.isForAde`)에 맡기는 것이라, 질문의 종류마다 따로 정할 것이 없다. 분류하다가 물은 이슈는 분류를 끝난 것으로 두어 다시 분류하지 않는다.
- 넘기기 전에 두 가지를 확인한다. 질문이 이미 끝났으면 담당자를 지정하지 않는다. 화면에서 답을 받은 작업을 `AssignmentStopper`가 취소하지 않게 하려는 것이다. 질문을 본 뒤에 쓰기 권한이 있는 사람이 붙인 `ade` 라벨이 있으면(`IssueHandover.leaveToAde`), 분류의 질문만 취소하고 `AssignmentStarter`가 시작하게 둔다. `ade` 라벨을 붙인 것이 ADE에 맡긴다는 더 분명한 뜻이기 때문이다.
- 작은 수정(T1)의 질문만 추천한 선택지를 답으로 저장한다. 고친 것이 PR로 올라와 검사를 거치기 때문이다. 등급은 물을 때 DB에서만 읽는다(`InquiryDraft.grade`). 분류의 질문이면 그 분류의 등급이고, 작업의 질문이면 `ade` 라벨로 맡길 때 적은 등급(`issue_assignment.grade`)이다. 목표의 질문은 넘기지도 추천을 따르지도 않고 다시 묻는다.
- 셋 가운데 무엇을 할지(`UnansweredRemoval`)는 질문의 댓글에 적고, 라벨을 뗐을 때는 그 댓글에 적은 대로 한다. 물은 뒤에 추천이나 등급이 바뀌어도 라벨을 뗀 사람이 읽은 것과 다르게 처리하지 않는다. 한 이슈에 넘기는 질문과 추천을 따르는 질문이 함께 있으면 모두 넘긴다. 추천을 따라도 담당자가 생긴 이슈의 작업은 취소되기 때문이다.
- 질문한 때와 댓글을 쓴 때, 라벨을 뗀 때는 모두 GitHub의 시각으로 비교한다. 질문한 때는 질문 댓글의 `created_at`이다. 라벨을 뗀 뒤에 달린 질문은 그 사람이 보지 못한 것이므로 라벨을 다시 붙인다.
- 이슈를 닫으면서 라벨을 뗀 것은 답으로 보지 않는다. 그래서 답을 읽기 전에 열려 있는지부터 확인한다. 닫혀 있으면 `closed_at`에 적고 5분마다만 확인한다.
- 답을 읽기 전에 `ade` 라벨이나 `/ade 목표`를 처리하면 질문을 거둬 답을 잃는다. 그래서 `AssignmentStarter`와 `GoalIssueStarter`는 라벨이 떼어졌는데 질문이 열려 있으면(`UnreadAnswers`) 다음 차례로 미룬다.
- `HELD`인 PR과 외부 PR의 승인 요청에서 라벨을 뗀 것은 병합하라는 뜻으로 보지 않는다. 같은 commit에는 다시 붙이지 않는다.
- PR의 질문에 Request changes로 답하고 라벨을 떼면 그 리뷰는 답이다. 작업이 끝난 뒤 `ReviewFixStarter`가 같은 내용을 다시 고치지 않게 뺀다(`isAnswerByLabel`). 저장한 답의 주소(`InquiryAnswer.url`)가 가리키는 리뷰만 뺀다. 글이 같거나 쓴 때가 가깝다는 것으로 짐작하면, 받지 않은 리뷰나 답한 뒤에 다시 남긴 리뷰를 알리지 않고 빠뜨린다. 그래서 답에 함께 읽은 다른 리뷰, 줄에 단 댓글이 있는 리뷰, 화면이나 `/ade`로 답하면서 남긴 리뷰는 시킨 것으로 둔다. 리뷰의 글 가운데 답에 넣지 않은 것이 있어도 빼지 않는다(`AnswerPart.isWhollyRead`). 이미 끝났거나, 화면에서 먼저 답했거나, 받지 않아 다시 답한 질문의 번호로 적은 줄과, 질문이 여럿일 때 번호를 적은 줄보다 앞에 번호 없이 고른 글은 agent에 넘기지 않았기 때문이다. 두 번 고치는 쪽이 빠뜨리는 쪽보다 낫다. 병합을 막는 것은 그대로다(`AutoMergeJudge.findRemark`).
- 라벨을 떼는 다른 자동화와 끝없이 주고받지 않게, 같은 질문에는 3번까지만 다시 붙인다(`reattached`).

### 서버가 멈추면

어디까지 했는지는 memory가 아니라 DB와 작업 공간에 있다. 그래서 강제로 꺼도 이어 간다.

- 켤 때 `InterruptedTaskRecoverer`가 `RUNNING`으로 남은 작업을 `QUEUED`로 돌린다. 어디부터 이을지는 꺼낼 때 `TaskClaimer`가 마지막 시도를 보고 정한다. 마지막 시도에서 agent가 성공했고, 그 결과를 버리지 않았고(검증 실패 등), 작업 공간이 남아 있으면 agent를 다시 실행하지 않고 검증부터 한다.
- Ctrl+C나 `SIGTERM`이면 `WorkerScheduler.stop`이 일을 바로 끊고, container를 지운 뒤 끝난다. 다시 켠 뒤의 복구는 강제로 껐을 때와 같은 코드다.
- 이때 `ClaudeCliAgentRunner`는 agent에게 멈추라고 하고 쓴 양을 8초까지 기다린다. 받은 것은 `AgentInterruptedException`에 담겨 `AttemptRunner`가 시도에 적는다. 그사이 일을 마쳤으면 성공으로 적어 다시 켠 뒤 검증부터 한다. agent를 띄우기 전이었으면 쓰지 않은 것으로 적는다. 받지 못했거나 강제로 껐으면 쓴 양을 모르는 것으로 센다. Codex는 멈춘 호출의 token을 알려 주지 않아 기다리지 않는다.
- `CrashRecoveryTest`가 진짜 서버를 임의의 순간에 죽이고 다시 켜면서 확인한다. `./gradlew test`에는 들지 않으므로, 이 부분을 고치면 `./gradlew crashTest`를 돌린다.

### 백업에서 되살리면

백업한 뒤의 일은 DB에 없고 GitHub에만 있다. 되살리는 명령이 `restoration`에 때를 적어 두면, 서버가 그 뒤 처음 켤 때 `RestorationSettler`로 정리한다. 알 수 없는 일은 다시 하지 않고 사람에게 맡긴다.

- 기다리던 작업은 `restored_task`에 적고 꺼내지 않는다(`TaskSql`). `RestoredTaskChecker`가 이미 연 PR을 GitHub에서 찾아 잇고, 없으면 `FAILED`로 끝낸다. 저장소나 token의 문제로 확인할 수 없어도 끝낸다.
- PR을 고치려고 기다리던 것은 그만두고, 기다리던 분석은 `FAILED`로 끝낸다. CI가 아직 실패한 채면 같은 commit에서도 다시 고친다.
- 사람의 답을 기다리던 작업은 `FAILED`로 끝내고 질문을 거둔다. PR을 고치다가 물은 것이면 고치기를 그만둔다. 백업한 뒤에 답해 이미 이어 갔을 수 있고, 이어받을 작업 공간도 없다.
- 되살리기 전에 쓴 댓글로는 시작하지 않는다. 이슈의 것은 `IssueRequestSubmitter`가, PR의 것은 `ReviewFixStarter`가 했는지 알 수 없다고 한 번 답한다. 질문의 답이면 PR의 것도 `IssueRequestSubmitter`가 알린다. PR에서는 서버가 남긴 답으로 이미 한 것을 가려낸다.
- 작업 공간은 백업보다 새것이라 모두 지운다. 남은 container가 거기에 쓰고 있을 수 있어 container부터 지운다.
- 이 작업의 PR이 이미 있는데 처음부터 다시 맡겼으면 `TaskPreparer`가 agent를 실행하지 않고 그 PR을 잇는다. push하면 PR의 branch를 덮어쓴다.
- `BackupRestoreTest`가 진짜 서버를 작업하는 중에 백업하고 되돌려 확인한다. `./gradlew crashTest`에 들어 있다.

### GitHub나 DB, 라이브러리를 받는 곳에 닿지 않으면

서버는 켜져 있는데 밖이 끊긴 때다. worker가 작업을 쥔 채 `OutageWaiter`로 기다렸다가 다시 한다. 1초부터 1분까지 간격을 늘리고, GitHub가 기다리라고 한 시간은 지킨다.

- 기다리는 곳은 agent를 준비할 때(`TaskPreparer`), push할 때(`TaskDeliverer`), 검증에 쓸 라이브러리를 받지 못했을 때(`TaskChecks`), 리뷰하기 전에 작업 공간을 새로 만들 때(`ReviewVerifier`), 분석을 준비할 때(`IssueAnalyzer`), agent와 분석의 결과를 저장할 때(`AttemptRunner`, `AnalysisFinisher`)다. 결과를 저장하는 것은 커밋됐는데 답만 받지 못했을 수 있어, 다시 하기 전에 이미 저장됐는지 본다.
- 기다리면 풀리는 실패인지는 `storage`가 가린다. GitHub API는 `GitHubRestClient.kt`, git은 `GitClones.isOutage`, DB는 `DatabaseOutages.kt`다. git은 오류의 문장으로 가리므로 git의 버전을 올리면 달라질 수 있다. 검증의 출력은 `domain`의 `CheckOutput`이 Gradle과 `mvnw`의 문구로, `PackageInstallOutput`이 npm, pnpm, yarn, corepack, pip, uv, go, Maven의 문구로 가린다. 없는 라이브러리(404)와 proxy가 막은 주소(403)는 기다리지 않는다. Gradle plugin 자체를 받지 못한 것은 없는 plugin을 적은 것과 문구가 같아 가리지 못하고, 검증 실패로 끝난다. 받은 plugin은 volume에 남으므로 처음 설치했을 때와 plugin의 버전을 바꿨을 때만 그렇다.
- 그 밖의 단계를 저장하지 못하면 `RUNNING`으로 남고, `AbandonedTaskRecoverer`가 1분마다 찾아 검증부터 다시 하게 한다.
- PR 열기, PR과 댓글 읽기, 답 달기는 기다리지 않는다. 1분마다 다시 돈다.
- `FaultInjectionTest`가 진짜 서버에 장애를 겹쳐 일으켜 확인한다. 지시(Goal)와 외부 PR은 `GoalFaultTest`가 본다. 이 부분을 고치면 `./gradlew faultTest`를 돌린다.

### 취소하면

`POST /tasks/<id>/cancel`은 DB에 취소를 적고(`task.cancel_state`), 돌고 있는 worker에 신호를 보낸다(`CancelSignals`). 정하는 것은 DB다. 신호는 빨리 멈추는 데만 쓴다. 신호를 놓쳐도 작업은 `CANCELED`로 끝난다(`TaskMover`).

## GitHub App

`ade.mode=app`이면 설정에 적은 token 대신 GitHub App의 설치 token을 쓴다. 이 절의 bean은 그때만 있다(`@ConditionalOnAppMode`).

| class | 하는 일 |
| --- | --- |
| `HttpGitHubApp` | App으로서 GitHub를 부른다. private key로 서명한 5분짜리 증명(JWT)을 요청마다 만든다. 저장소 하나와 필요한 권한만 든 token을 받는다 |
| `InstallationTokens` | 받은 token을 저장소마다 하나씩 memory에 둔다. GitHub가 준 끝나는 때(`expires_at`)의 10분 전부터 새로 받는다. 함께 물어도 한 번만 받는다 |
| `AppCredentialProvider` | `GitHubCredentialProvider`의 구현. 프로젝트의 지금 이름과 token을 준다. 막힌 프로젝트, 볼 수 없는 저장소, 다른 workspace의 설치, 프로젝트가 아닌 저장소에는 주지 않는다 |
| `AppCommitAuthors` | 커밋 작성자를 App의 봇 계정(`<봇 ID>+<slug>[bot]@users.noreply.github.com`)으로 정한다. 봇 ID는 GitHub에서 조회해 memory에 둔다 |
| `InstallationSynchronizer` | 설치와 저장소의 table을 GitHub의 지금 상태에 맞춘다. 켤 때와 5분마다, webhook을 받았을 때, 사람이 누를 때 같은 코드가 한다 |
| `InstallationBlocker` | 권한을 잃은 것을 적고 그 프로젝트를 막는다(`ProjectBlocker`) |
| `WebhookReceiver`, `DeliveryHandler` | `POST /webhooks/github`의 서명을 보고 적어 둔다(`github_delivery`). 나중에 그 설치를 맞춘다 |

- 저장소는 GitHub의 숫자 id로 가린다. 이름이 바뀌면 이름만 바꾼다. 같은 이름을 다시 쓰는 저장소는 다른 저장소다. 맞추기 전이라 서버가 옛 이름을 알고 있어도, token이 다른 저장소에는 통하지 않는다.
- 저장소가 다른 설치로 옮겨졌거나, 목록에서 빠졌거나, 설치가 멈추거나 지워지면 프로젝트를 `BLOCKED`로 만든다. 권한을 되찾아도 저절로 풀지 않는다. 기록은 지우지 않는다.
- GitHub에서 끝까지 읽지 못했으면 아무것도 바꾸지 않는다. 설치가 없다는 답은 목록에서 한 번 더 확인하고, 저장소의 수가 GitHub가 말한 수와 다르면 읽는 사이에 바뀐 것으로 보고 다음에 다시 읽는다.
- webhook의 내용으로는 막기만 한다. 나머지는 GitHub에 다시 물어 맞추므로, 두 번 오거나 순서가 바뀌거나 빠져도 결과가 같다. 하지 못하면 간격을 늘려 다시 하고, 8번 실패하면 5분마다 맞추는 것에 맡긴다. secret(`ade.app.webhook-secret`)이 없으면 404로 답한다. 서명은 본문만 지키므로, 전에 받은 것을 이름만 바꿔 다시 보내면 또 받는다. 그래도 막히기만 하고, GitHub에 다시 묻기 때문에 권한이 늘지 않는다.
- ADE의 커밋과 사람의 커밋은 이메일로 구분한다. 봇 계정의 이메일과, 전에 쓰던 `ade@localhost`를 모두 ADE의 것으로 본다. 봇 계정인지는 설정의 `ade.app.slug`로 판단하고 GitHub를 호출하지 않는다. GitHub가 PR에 기준 브랜치를 합친 커밋도 작성자는 봇이다. 그래서 푸시한 커밋을 찾을 때는(`GitWorkspaceManager.findPushed`) committer가 GitHub인 것을 뺀다.
- 봇 계정을 조회하지 못했거나 `ade.app.slug`가 App의 실제 이름과 다르면 `ade@localhost`로 커밋하고 경고를 남긴다. 작성자 표시 때문에 완성된 작업의 푸시를 미루거나 실패로 처리하지 않는다. 다음 커밋에서 다시 조회한다.
- 테스트는 `FakeGitHubApp`(`src/demo`)을 쓴다. 저장소 여럿, 설치, token의 범위와 기한, 로그인, webhook을 흉내 낸다. `AppModeTest`를 상속하면 이것에 연결한 서버에서 돈다.

## 프로젝트로 등록한 저장소

`ade.mode=app`이면 저장소를 설정 파일이 아니라 DB의 프로젝트로 등록한다([#184](https://github.com/tlswltjq/spring-ade/issues/184)). 적지 않으면(`local`) 앞에 적은 그대로 돈다.

- **무엇을 따르나.** 작업과 분석은 접수할 때의 프로젝트(`project_id`)와 설정(`revision_id`)을 적고 끝까지 그 설정을 따른다. 저장소의 이름만은 지금의 것을 쓴다. `DatabaseProjectCatalog`가 준다. 같은 저장소인지는 이름이 아니라 `RepositoryRef.key`로 가린다. 이름은 바뀌고 다른 저장소가 다시 쓴다.
- **언제 일하나.** `ProjectGate`가 한곳에서 정한다. 새로 접수하고 꺼내는 것은 `READY`일 때만이다. push하고 PR을 열고 댓글을 다는 것은 `PAUSED`여도 된다. 하던 일은 끝낸다. `BLOCKED`면 둘 다 안 된다. 꺼내는 SQL의 조건은 `ProjectSql.READY_IDS`이고, 꺼내는 트랜잭션에서 프로젝트를 잠그고 다시 본다.
- **막히면.** `ProjectBlocker`가 실행 중인 작업과 분석을 취소하고 기다리는 것은 둔다. 끊긴 작업도 이어 가지 않고 `FAILED`로 끝낸다. push하기 바로 앞에서 알았으면 결과를 남겨 두어, 권한을 되찾은 뒤 다시 맡기면 검증부터 이어 간다. PR을 열거나 댓글을 다는 것은 권한을 되찾을 때까지 미룬다. 댓글은 하루가 지나면 그만둔다.
- **댓글.** `ade.app.operator-id`에 적은 GitHub 사용자가 쓴 `/ade`만 받는다(`RequestPolicy`). 어디까지 읽었는지는 `project`에 있고, 다시 시작하면 그때부터 본다. 멈춘 사이의 댓글은 하지 않는다. 멈추기 바로 전에 쓰고 아직 읽지 않은 것(1분 안쪽, PR을 고치는 중이었으면 그동안의 것)도 하지 않으므로 다시 쓴다. 이미 한 댓글은 주소에서 저장소의 이름을 뺀 것(`Remark.key`)으로 가린다. 멈추거나 막힌 프로젝트의 이슈와 PR은 읽지 않는다.
- **누가 보나.** 화면과 API의 `application`은 먼저 `RecordAccess`에 묻는다. 남의 작업 공간의 것은 없는 것과 똑같이 답한다. 에이전트와 자원은 서버에 하나씩이라 함께 본다. worker는 이것을 거치지 않는다.
- **옛 기록.** `local`로 쓰던 때의 기록은 이름만 안다. 사람이 이름과 프로젝트를 이어 주면 `RecordMigrator`가 한 트랜잭션에서 옮긴다. 옮기기 전에는 볼 수만 있고 실행하지 않는다. 실행 중인 일이 있거나 진행 중인 일이 겹치면 하나도 옮기지 않는다. 댓글을 읽던 곳도 이어받지만, 프로젝트를 멈춘 적이 있으면 그대로 둔다. clone의 자리가 바뀌므로, agent가 끝나고 push하지 않은 작업은 agent를 다시 실행한다.

## 지시 하나를 끝까지 하기

사람이 프로젝트에 적은 지시 하나가 Goal이다. Goal은 나누는 작업, 고치는 작업, 자동 병합을 이어 붙일 뿐이고, 저마다의 일은 앞에 적은 길로 한다. 쓰는 법은 [사용 설명서](guide.md#지시-하나로-끝까지-맡기기)에 있다.

```mermaid
flowchart TD
    start([지시]) --> own[Goal의 이슈를 만든다]
    own --> plan[나눈다: goal-planner가 기준 branch를 읽는다]
    plan -->|ISSUES| work[이슈를 만들고 순서대로 맡긴다]
    work --> merge[PR을 열고 리뷰하고 병합한다]
    merge -->|모두 멈췄다| plan
    plan -->|QUESTION| ask[사람에게 묻는다]
    work -->|사람이 볼 것만 남았다, 상한| ask
    ask -->|답| plan
    plan -->|DONE| ci{본 commit의 CI가 통과했나}
    ci -->|예| done([끝])
    ci -->|아니오| ask
```

`GoalScheduler`가 1분마다 `GoalAdvancer`를 불러 끝나지 않은 Goal을 한 걸음씩 옮긴다. 한 바퀴는 `goal_round`, 나눈 이슈는 `goal_issue`다.

| 하는 일 | 곳 |
| --- | --- |
| 사람이 쓴 이슈의 `/ade 목표`로 시작한다 | `GoalIssueStarter`. 저장은 화면과 같은 `GoalStarter` |
| 다음 걸음을 고른다. 묻는 까닭도 여기서 정한다 | `GoalStepChooser`. 걸음과 물음의 글은 `GoalStep`, `GoalObstacle` |
| 이슈마다 어디까지 왔는지 PR과 작업에서 읽는다 | `GoalProgressReader` |
| 고른 걸음을 하고, 답을 따른다 | `GoalAdvancer` |
| 이슈를 만들고 닫는다 | `GoalPublisher`, `HttpGoalIssues`. 다 끝난 것은 `GoalCleaner` |
| 나누는 agent에게 하는 말, 답을 읽고 적는 것 | `GoalPlanPromptWriter`, `GoalPlanReader`, `GoalPlanRecorder` |
| 도중에 바꾼 지시를 받고, 하지 않기로 한 작업을 취소하고 PR을 닫는다 | `GoalReviser`, `GoalWithdrawer`. 이슈의 댓글은 `GoalCommander` |
| 묻기, 멈추기, 상태 바꾸기 | `GoalDesk`, `GoalQuestions`([사람에게 물을 때](#사람에게-물을-때)), `GoalStopper` |
| 끝내고, 이슈에 결과를 알린다 | `GoalFinisher`. 글은 `GoalIssueWriter` |
| 작업의 실행과 병합에서 Goal의 상한과 멈춤을 지킨다 | [Goal에 속한 작업](#goal에-속한-작업) |

- **다음 걸음은 DB와 GitHub만 보고 고른다.** 어디까지 했는지 memory에 두지 않는다. 서버가 언제 멈춰도 다시 켜면 같은 걸음을 고르고, 걸음마다 Goal을 잠그고 상태와 바퀴가 그대로인지 다시 본 뒤 저장한다.
- **이슈는 만들기 전에 적는다.** `issue_requested_at`을 적고 만들라고 하고, 답을 받으면 번호를 적는다. 때만 있고 번호가 없으면 만들어졌는지 모르는 것이다. 2분을 기다려 본문의 보이지 않는 표시로 찾고, 없을 때만 다시 만든다. 방금 만든 이슈는 GitHub의 목록에 늦게 나온다.
- **사람이 쓴 이슈에서 시작한 Goal은 하는 동안만 그 이슈를 가진다.** `goal.issue_adopted`가 켜진 Goal은 끝나거나 멈추면 이슈를 놓아(`GoalRepository.OWNS_ISSUE`) 다시 작업이나 Goal을 시작할 수 있다. 서버가 만든 이슈가 아니라 멈췄을 때 닫지 않는다. 겹치는 일이 있는지는 `TaskSubmitter`와 같은 자리(`projectGate.lockSubmissions`)를 잠그고 본다. 기다린 뒤에 앞의 접수가 저장한 것이 보이려면 트랜잭션이 READ COMMITTED여야 한다. 이슈에 일을 접수하는 곳(`TaskSubmitter`, `AnalysisSubmitter`, `TaskRetrier`, `GoalStarter`)은 모두 그렇다. 끝난 뒤에 그 이슈에 새로 맡긴 일이 있으면 이슈를 닫지 않는다(`GoalRepository.isIssueReused`).
- **지시는 시작할 때 읽은 이슈를 서버에 적은 것이다.** 사람이 읽지 않고 병합하는 일이라, 그 뒤에 고친 본문은 보지 않고 `GoalReviser`로만 바꾼다. 같은 까닭으로 운영자가 쓴 이슈와 댓글만 넣는다.
- **나누는 agent의 말을 그대로 믿지 않는다.** 답은 정해 둔 모양의 JSON이어야 하고, 근거로 댄 파일은 읽기 시작한 commit에 있어야 한다. 끝났다는 답은 그 commit의 CI까지 통과해야 받아들인다. 근거가 정말 요구 사항을 채우는지는 확인하지 못한다.
- **묻는 까닭이 사라지면 답이 없어도 이어 간다.** 물어 둔 Goal도 1분마다 다시 고른다. 사람이 넘겨받은 PR을 병합하면 질문을 거두고 계속한다. 지금 물어 둔 것과 같은지는 `goal.note`로 견주므로, 이미 쓰고 있는 `GoalObstacle`의 `question`을 고치면 기다리던 질문을 거두고 새로 묻는다.
- **확인하지 못한 "바꿀 것이 없다"는 이룬 것이 아니다.** `GoalProgressReader`가 실패로 읽어 뒤의 이슈를 막고, 다음 바퀴의 나누는 agent가 그 이유를 읽는다. 이루지 못한 이슈는 `not_planned`로 닫는다.
- **기다리는 작업이 이슈의 마지막 작업이 아닐 수 있다.** 사람이 이슈를 따로 다시 맡기면 그렇다. 먼저 끝나야 할 이슈의 상태는 이슈의 번호로 찾아 읽는다. 이슈는 끝났는데 기다리던 옛 작업이 멈췄거나 사람을 기다리면, 목표가 끝없이 기다리지 않게 사람에게 묻는다.
- **지시를 바꾸면 하던 것을 버리지 않고 바퀴만 끊는다.** `GoalReviser`는 지시를 `goal_instruction`에 더하고 `revising_since`를 적기만 한다. 다음 걸음에서 `GoalAdvancer`가 바퀴를 닫고 새로 나눈다. 끝나지 않은 이슈는 `OPEN`으로 이어지고, 나누는 agent가 `stop`에 적은 것만 `WITHDRAWN`이 된다. 이 바퀴는 상한에 세지 않는다.
- **agent가 시작한 뒤에 바뀐 지시는 그 agent가 보지 못했다.** `GoalPlanRecorder`가 답을 버리고 바퀴를 닫는다. 볼 수 있었는지는 시도의 `started_at`과 지시의 `created_at`으로 가른다(`GoalPlanTerms`).
- **그만둔 PR을 모두 닫아야 다시 병합한다.** `revising_since`는 `GoalWithdrawer`가 끝나야 지운다. 까닭을 PR에 적은 뒤에 닫으므로 그사이 서버가 멈춰도 빠지지 않고, `Reply.once`라 다시 해도 하나다. GitHub가 닫지 못하게 하면 목표가 멈춘 채 1분마다 다시 하고, 화면이 어느 PR인지 알린다. 사람이 닫아도 이어 간다.
- **끝났다는 답은 본 코드 뒤에 병합한 것이 없을 때만 받는다.** 나누는 사이에 병합한 것이 있으면 바퀴를 닫고 다시 본다.
- **`DONE`으로 끝내는 것은 `GoalFinisher`만 한다.** 끝내는 트랜잭션에서 결과의 댓글(`reply`)도 적으므로 둘 가운데 하나만 남지 않고, 이미 끝난 Goal은 다시 끝낼 수 없어 두 번 알리지 않는다. 질문과 달리 답을 기다리는 일이 없어, 다른 댓글처럼 하루 동안 달지 못하면 그만둔다.

## 이슈 등록하기

ADE가 GitHub에 등록하는 이슈는 셋이다. 목표를 나눈 이슈는 앞 절의 `goal_issue`이고, 사람이 화면에서 적은 것과 에이전트가 작업 중에 발견한 것은 `filed_issue`(`FiledIssue`)다. `ade.mode=app`에만 있다([#360](https://github.com/tlswltjq/spring-ade/issues/360)).

```mermaid
flowchart LR
    screen[프로젝트의 이슈 화면] -->|IssueRegistrar| row[(filed_issue)]
    agent[작업과 리뷰의 응답] -->|FindingRecorder| row
    row -->|IssueFiler| same{같은 이슈가 있나}
    same -->|예| dup([등록하지 않는다])
    same -->|아니오| issue([GitHub 이슈])
```

| 하는 일 | 곳 |
| --- | --- |
| 에이전트에게 적는 방법과 이미 있는 이슈의 제목을 알려 준다 | `FindingPromptWriter`. 작업, 고치기, 병합 전 리뷰의 프롬프트에 들어간다 |
| 응답에서 정한 모양(`ade-finding`)을 읽는다 | `AgentFinding`. 모양을 찾는 것은 `AgentNoChange`와 같은 `AgentBlocks` |
| 등록할 것으로 적고 응답에서 뺀다. 작업 하나에서 3개까지다 | `FindingRecorder` |
| 보이지 않는 글자와 비밀 값을 빼고, 이슈의 제목과 본문을 쓴다 | `FiledIssueWriter` |
| 같은 이슈가 있는지 보고 GitHub에 만든다 | `IssueFiler`, `HttpGoalIssues` |
| 이슈의 출처와 단계를 읽는다 | `FiledIssues.find` |

- **시도를 저장하는 트랜잭션에서 함께 적는다.** 도중에 서버가 멈춰도 발견한 문제를 잃거나 두 번 적지 않는다. 응답에서 바로 빼므로 PR의 본문과 댓글, 리뷰의 판정을 읽는 코드는 이 모양을 몰라도 된다.
- **만들기 전에 적는 것은 목표의 이슈와 같다.** `issue_requested_at`만 있고 번호가 없으면 5분을 기다려 본문의 표시로 찾고, 없을 때만 다시 만든다. 백업에서 되살렸으면 아직 만들지 않은 것도 모두 이렇게 찾는다(`doubtAll`).
- **같은 이슈인지는 제목으로만 본다.** 띄어쓰기, 대소문자와 뜻이 없는 문장 부호를 빼고 견준다(`IssueDraft.titleKey`). 비슷한 제목까지 같다고 보면 다른 문제를 버릴 수 있다. 말만 다른 것은 프롬프트에 넣은 이슈 목록을 보고 에이전트가 적지 않게 한다. 한 작업의 다른 시도가 같은 줄을 근거로 든 것도 같은 문제로 보되, 제목이 다르면 응답에 제목을 남긴다.
- **에이전트가 발견한 것은 ADE가 등록했다가 사람이 하지 않기로 하고 닫은 이슈(not planned)와도 견준다.** 닫은 것을 되풀이해 등록하지 않는다. 사람이 쓰고 닫은 이슈까지 찾지는 않는다. 끝내고 닫은 이슈와 제목이 같으면 다시 생긴 문제로 보고 등록한다.
- **단계는 이슈가 이슈를 낳는 일을 끊으려고 적는다.** 화면에서 등록하면 0, 사람이 쓴 이슈의 작업에서 발견하면 1, ADE가 만든 이슈, 외부 PR, 승인받은 외부인의 이슈에서 발견하면 그보다 하나 크다. 2부터는 사람이 정해야 시작한다(`FiledIssue.mayStartAlone`).
- **등록한 이슈의 글은 DB의 것을 쓴다.** 목표의 이슈처럼 `HttpIssueReader`가 GitHub의 본문 대신 적어 둔 글을 에이전트에게 넘긴다. 저장소의 다른 구성원이 고친 본문은 따르지 않는다.

## 이슈 분석

`RunNextAnalysis`가 부른다. agent container를 쓰지 않고 서버 안에서 모델을 부른다.

1. `AnalysisClaimer`가 작업과 같은 방법으로 자원을 예약한다.
2. `IssueAnalyzer`가 모델에게 읽기 도구를 주고 답을 받기를 되풀이한다. 도구는 `AnalysisTools`에 있고, 저장소는 git으로 commit을 직접 읽는다(`GitRepositorySnapshots`). 호출마다 시간, 금액, 횟수의 상한을 본다. API가 바쁘거나 사용 한도에 걸렸다고 답하면(`ModelBusyException`) 대화를 쥔 채 한 시간까지 기다렸다가 이어 간다. 처음부터 다시 하면 그때까지 쓴 token을 또 쓴다. 5분 넘게 기다렸으면 앞의 대화가 cache에서 지워진 것으로 보고 예약한 금액을 넘지 않는지 다시 본다.
3. 모델이 제안을 내면 `PlanReader`가 형식과 근거 파일, 제안의 순서를 확인한다. 사람이 정할 것(질문)도 함께 낸다. 틀리면 이유를 돌려주고 다시 내게 한다.
4. 사람이 화면(`/ui/analyses/<id>`)이나 API로 질문에 답한다(`QuestionAnswerer`). 제안 없이 질문만 낸 분석이면 그 답으로 새 분석을 맡기거나 답하지 않기로 한다(`AnalysisContinuer`). 앞서 묻고 답한 것은 새 분석을 꺼낼 때 읽어 이슈 뒤에 붙인다.
5. 사람이 제안을 맡기면(`ProposalDecider`) 그때 작업이 생긴다. 답은 지시 뒤에 붙고, 제안의 순서는 작업의 `after`가 된다. 제안에는 앞의 제안을 하나만 적는다. 제안을 버리면 뒤의 제안이 그 앞의 것을 이어받는데, 여럿이면 무엇을 이어받는지 사람이 알아보기 어렵다. 붙이는 글과 길이는 `AnalysisRecord.instructionOf`와 `excessOf`가 정하고, 화면도 이것으로 미리 보여 준다. 적는 동안 세는 `form.js`는 서버와 같게 고친다.
6. 뒤의 제안이 기다리는 제안을 버리면 순서가 바뀐다(`AnalysisRecord.findDiscardEffect`). 화면은 보여 준 순서를 함께 보내고, `ProposalDecider`는 그 분석의 제안을 모두 잠근 뒤 다시 견주어 달라졌으면 버리지 않는다.

사람이 정할 것이 남은 분석은 `ProjectSql.UNDECIDED` 한 곳에서 가린다. 할 일의 수, 할 일 화면, 첫 화면, 목록이 모두 이것을 쓴다. 질문만 낸 분석이 지금 어떤지(`AnswerState`)도 같은 조건에서 나온다. 제안 없이 질문만 냈는지는 끝낼 때 `analysis.asks_only`에 적는다.

## 열린 이슈 수집

GitHub의 이슈 목록에는 PR도 섞여 있습니다. `HttpIssueTracker`는 한 페이지에 100건씩 읽고, 페이지마다 PR과 앞에서 읽은 이슈 번호를 제외합니다. 읽은 건수에는 PR과 중복 항목도 포함합니다. [#412](https://github.com/tlswltjq/spring-ade/issues/412)에서 목록을 쓰는 목적에 따라 조회를 끝내는 기준을 나눴습니다.

```mermaid
flowchart TB
    github["GitHub 열린 이슈와 PR"] --> pages["HttpIssueTracker<br/>100건씩 조회"]
    pages -->|최근 등록순| collect["분류 대상<br/>기준 시각 이후를 모두 포함"]
    pages -->|최근 등록순| context["분류 참고 목록<br/>최대 500건 조회"]
    pages -->|오래된 순| label["ade 라벨이 붙은 항목<br/>마지막 쪽까지 조회"]
    collect --> collector["IssueCollector<br/>설정 시각과 접수 이력 확인"]
    collector --> triage[("issue_triage")]
    triage --> model["IssueTriager<br/>이슈 분류"]
    context -.-> model
    label --> assign["IssueAssigner<br/>담당자와 라벨 권한 확인"]
    assign --> starter["AssignmentStarter<br/>선행 이슈와 중복 작업 확인"]
    starter --> task[("issue_assignment · task")]
    label --> missing["AssignmentStopper<br/>진행 중인 이슈가 목록에서 빠짐"]
    missing --> check["이슈를 개별 조회해 취소 여부 확인"]
    pages -->|조회 실패| retry["해당 목록을 버리고 다음 주기에 재시도"]
```

분류 기준 시각은 설정을 켠 시각에서 서버와 GitHub의 시계 차이를 고려해 1분을 뺀 값입니다. 분류 대상은 첫 500건을 포함해 읽되, 그 뒤에도 기준 시각과 같거나 더 최근인 항목이 있으면 계속 읽습니다. 예를 들어 500번째 항목이 기준 시각과 정확히 같으면 6페이지도 확인합니다. 마지막 페이지에 100건이 안 되면 세 경로 모두 거기서 멈춥니다.

각 경로는 목록을 독립적으로 조회합니다. 한 페이지라도 읽지 못하면 그 목록으로는 접수하거나 취소하지 않습니다. 조회 도중 항목이 닫혀 페이지 경계에서 빠진 이슈는 다음 주기에 첫 페이지부터 다시 확인합니다.

## 새 이슈 분류

이슈 자동 처리를 켠 프로젝트(`project_issue_flow`)에서 새 이슈를 모델로 분류하고, 결과를 라벨과 댓글로 남긴다. 분류 한 건은 `issue_triage`의 행 하나이고, 작업(`task`)과는 별개다.

1. `IssueCollector`가 열린 이슈 중 자동 처리를 켠 뒤에 등록된 이슈를 `WAITING`으로 저장합니다. [분류 대상 목록](#열린-이슈-수집)은 `IssueTracker.findOpenSince`로 읽습니다. Goal이 만든 이슈는 넣지 않습니다. 화면이나 작업에서 등록한 이슈(`filed_issue`)는 넣습니다. ADE가 GitHub에 만들고 있어 아직 번호를 모르는 이슈가 있으면, 그 번호를 알 때까지 ADE의 이름으로 등록됐지만 번호를 모르는 것은 넣지 않습니다.
2. `TriageClaimer`가 하나를 골라 `RUNNING`으로 바꾸고 자원을 예약한다. 저장소에 권한이 있는 사람의 이슈가 먼저다. 구독의 동시 실행 수는 차지하지 않지만 사용 한도와 예산은 지킨다(`ResourceReserver.reserveAside`).
3. `IssueTriager`가 이슈, README, `INTENT.md`, 다른 이슈의 제목을 모아 모델에 묻는다. `ClaudeCliIssueClassifier`가 작업 공간을 연결하지 않은 container에서 도구 없는 Claude Code를 실행한다. CLI는 도구가 없어도 글에 있는 `@경로`의 파일을 스스로 읽어 붙이므로, 이 기능을 끄고(`CLAUDE_CODE_DISABLE_ATTACHMENTS`) 글의 `@`도 다른 글자로 바꾼다.
4. `TriageAnswerReader`가 답의 형식을 확인한다. 모르는 값이 있거나 목록에 없는 이슈를 중복이라고 하면 답을 버리고 다시 묻는다. 이유에서는 멘션, 링크, HTML을 뺀다. 모델이 오류를 내면 그 내용은 화면에만 보여 주고 공개 댓글에는 적지 않는다.
   저장소에 `INTENT.md`가 있으면 완료 조건이 있는지도 답하게 한다. `CriteriaChecker`가 이슈를 다시 읽어, 스스로 시작할 이슈(`SelfStartJudge`)이면서 등급이 T2이고 완료 조건이 없으면 결론을 `NEEDS_CRITERIA`로 바꾼다. 모델은 이 결론을 고를 수 없다. 모델이 완료 조건이 있는지 답하지 않으면 없는 것으로 본다. 답을 버리고 다시 물으면, 완료 조건이 없어도 되는 이슈까지 분류하지 못한다. GitHub에서 확인하지 못하면 묻되, "분류만"인 프로젝트와 외부인의 이슈에는 묻지 않는다. ADE가 작업하다가 등록한 이슈는 완료 조건을 물어 답을 받기 전까지, 모델이 완료 조건이 있다고 답해도 없는 것으로 본다. 답을 받은 뒤에는 그 답이 완료 조건을 정했는지 모델이 판단한다. 초안을 승인한 답이 있으면 모델이 다시 없다고 해도 묻지 않는다. 그러지 않으면 승인해도 질문이 되풀이될 수 있다. 이슈가 닫혔다가 다시 열렸으면(`issue_triage.revived_at`) 내용이 바뀌었을 수 있어, 그 전에 받은 완료 조건의 답은 쓰지 않는다. 완료 조건이 없다는 것은 `issue_triage.lacks_criteria`에 남긴다. 분류한 뒤에 사람이 등급을 T2로 바꾸면 라벨을 붙이기 전(`TriageLabeler`)과 시작하기 전(`AssignmentStarter`)에 이것을 다시 본다.
5. `TriageFinisher`가 결과와 댓글을 한 트랜잭션에 저장하고, `TriageLabeler`가 라벨을 붙인다. 라벨을 붙이지 못하면 1분마다 하루 동안 다시 시도한다. 댓글은 다른 댓글과 같이 `ReplySender`가 보낸다.
6. 결론이 "정보 부족", "사람의 결정 필요", "완료 조건 확인 필요"이거나 분류에 실패했으면, 5번에서 댓글 대신 질문(`InquirySubject.Triage`)을 저장한다. 이때는 종류와 등급 라벨을 붙이지 않는다. 답을 받으면 `InquiryDesk`가 같은 행을 `WAITING`으로 되돌리고, `TriagePromptWriter`가 그동안의 질문과 답을 넣어 다시 분류한다. 모델이 선택지를 적지 않아도 추천할 선택지 하나는 서버가 넣는다. 없으면 라벨만 떼어 진행하는 방법을 쓸 수 없다. `INTENT.md`가 있는 저장소에서 결정을 물을 때는 `INTENT.md`와 어긋나지 않는 방향을 넣는다. 완료 조건의 초안은 질문의 배경에 넣고, 승인하면 분류 결과의 댓글에 다시 적는다(`TriageCommentWriter`). 완료 조건의 질문에는 사람이 붙인 등급을 적는다(`CriteriaChecker`). T2의 질문이므로 댓글 없이 라벨만 떼면 초안을 승인한 것이 아니라 라벨을 뗀 사람에게 넘긴다(`UnansweredRemoval`). 글로 쓴 답이면 초안을 받아들인 것인지 고친 것인지 서버가 알 수 없어 답변과 초안을 함께 적는다. 초안은 질문에, 승인은 답에 따로 있어, 작업하는 agent와 리뷰어가 무엇이 정해졌는지 한곳에서 볼 수 없기 때문이다. 이미 작업이나 목표를 시작했거나 프로젝트를 보관했으면 묻지 않고 결과만 적는다. `TriageFinisher`는 프로젝트를 먼저 잠근 뒤에 읽는다. 잠그기 전에 읽으면 그사이에 저장한 작업이 보이지 않는다.

서버가 분류 중에 멈추면 다시 켰을 때 `RUNNING`을 `WAITING`으로 돌려 1분 뒤에 다시 한다. 얼마를 썼는지 모르므로 예약한 금액을 모두 쓴 것으로 센다. 멈춘 것도 시도한 횟수에 넣는다. 세 번째 시도였으면 다시 하지 않고 `FAILED`로 끝낸다. 설정을 끄면 기다리던 이슈는 버리고 분류 질문은 취소한다. 백업에서 되살리면 모든 프로젝트에서 꺼진다(`RestorationSettler`).

## `ade` 라벨로 맡긴 이슈

이슈 자동 처리를 켠 프로젝트에서 `ade` 라벨이 붙은 이슈의 작업을 시작한다. 라벨을 한 번 붙인 것이 `issue_assignment`의 행 하나이고, 그 행에 시작한 작업이나 시작하지 않은 이유가 있다. 라벨을 붙인 때(GitHub의 시각)가 유일 제약에 들어 있어, 서버가 다시 켜져도 같은 라벨로 두 번 시작하지 않는다.

1. 1분마다 `AssignmentStopper`가 라벨로 시작해 아직 PR을 열지 않은 작업을 확인합니다. 담당자 없이 `ade` 라벨이 붙은 열린 이슈 목록에 없으면 개별 조회로 다시 확인한 뒤 취소합니다. 설정을 끄거나 프로젝트를 멈춰도 확인합니다. 그다음 `IssueAssigner`가 라벨이 붙은 열린 이슈를 [마지막 페이지까지 읽습니다](#열린-이슈-수집). 이슈 하나를 처리하지 못해도 나머지는 이어서 합니다(`forEachIssue`).
2. `AdeLabelReader`가 라벨을 누가 언제 붙였는지 이슈의 이벤트에서 읽고, 사람이면 쓰기 권한을 확인한다. 이슈의 `updated_at`이 그대로면 앞에서 읽은 것을 쓴다. 설정을 켜기 전에 붙인 라벨은 보지 않는다.
3. `AssignmentStarter`가 나머지 조건(분류 중, 라벨보다 나중에 나온 질문과 답, 먼저 끝나야 할 이슈, 겹치는 작업과 PR)을 확인하고 `TaskSubmitter`로 접수한다. 작업, `issue_assignment`의 행, 시작 댓글을 한 트랜잭션에 저장한다.
   분류하다가 물은 질문이나 그 답이 라벨보다 나중이면, 라벨을 붙인 사람은 그것을 보지 못한 것이다. 그래서 답을 반영해 다시 분류한 결과가 "작업 필요"일 때만 시작하고, 아니면 이유를 적고 라벨을 다시 붙여 달라고 한다(`LaterDecision`). 질문을 보고 붙인 라벨이면 바로 시작하고 질문은 취소한다. 완료 조건만 묻는 질문이면 할 일은 분명하므로, 보지 못하고 붙인 라벨이어도 시작한다.
4. 작성자에게 쓰기 권한이 없으면 라벨을 붙인 뒤에 수정했는지 확인하고, 그때의 제목과 본문을 작업과 함께 저장한다. 그 뒤로 `HttpIssueReader`는 그 작업에 GitHub의 글 대신 저장한 글을 돌려주고, `IssueTitles`는 커밋과 PR에 저장한 제목을 쓴다. 본문은 GitHub가 화면에 보이는 글만 뽑은 `bodyText`이다. 원문에서 숨은 글을 직접 찾아 빼면 GitHub와 다르게 해석하는 곳마다 빠져나간다. 작성자의 댓글, 분류 결과 댓글, 본문이 가리키는 이슈는 승인한 뒤에 작성자가 바꿀 수 있어 넣지 않는다. REST API는 본문을 언제 고쳤는지 알려 주지 않아 이것만 GraphQL로 읽는다.
5. `TriageLabeler`는 설정이 `AUTO`이면 분류가 끝난 작은 이슈에 `ade` 라벨을 붙인다. 붙여도 되는지는 `SelfStartJudge`가 정한다. 작업은 위와 같은 길로 시작한다. 이미 맡긴 작업이 있거나 라벨을 뗀 기록이 있으면 붙이지 않는다. ADE가 등록한 이슈도 분류해서 시작하되, 두 단계 이상 떨어진 것(`FiledIssue.mayStartAlone`)과, 쓰기 권한이 없는 사람의 이슈를 처리하다 발견한 것은 사람이 붙인다. 화면에서 직접 맡긴 작업에는 라벨로 승인한 글이 없어, 발견한 작업의 이슈를 누가 썼는지 다시 확인한다.
6. 사람이 화면에서 다시 시도한 작업은 라벨에서 푼다(`released_at`). 그 뒤로는 라벨을 떼도 취소하지 않는다.

라벨은 작업을 시작해도 된다는 승인이다. PR을 병합할지는 라벨과 상관없이 [같은 기준](#등급과-심층-리뷰)으로 정한다.

## 프로젝트의 등록과 확인

`ade.mode=app`이면 저장소를 설정 파일이 아니라 화면이나 API(`/api/v1/projects`)로 등록한다([#186](https://github.com/tlswltjq/spring-ade/issues/186)). 등록하고 활성화하는 데 서버를 다시 켜지 않는다.

```mermaid
stateDiagram-v2
    [*] --> DRAFT: 등록
    DRAFT --> VERIFYING: 첫 설정의 확인을 맡겼다
    VERIFYING --> DRAFT: 확인이 끝났다, 취소했다
    DRAFT --> READY: 확인에 성공한 설정을 활성화했다
    READY --> PAUSED
    PAUSED --> READY
    READY --> BLOCKED: 저장소를 볼 권한을 잃었다
    BLOCKED --> PAUSED: 다시 확인했다
    PAUSED --> ARCHIVED
    ARCHIVED --> DRAFT: 되살렸다
```

허용하는 전이는 `ProjectState.canMoveTo`에 모두 있다.

| 순서 | class | 하는 일 |
| --- | --- | --- |
| 1 | `InstallationReader`, `ProjectRegistrar` | 로그인한 사람의 token으로 볼 수 있는 저장소를 읽는다. 등록하기 바로 전에 다시 물어, 그 사람이 관리자인 저장소만 초안으로 만든다. 저장소의 명령은 아직 실행하지 않는다 |
| 2 | `SettingsSuggester` | 빌드 파일을 읽어 기준 branch, 검증 명령, 실행 환경을 제안한다. 맨 위에 실행할 것이 없으면 하위 폴더에서 찾고, `includeBuild`로 함께 쓰는 폴더는 `dependsOn`에 적는다. 파일을 읽기만 한다 |
| 3 | `ProjectSettingsWriter` | 설정을 새 버전(`ProjectRevision`)으로 저장한다. 저장한 것은 바뀌지 않는다. 고른 실행 환경의 내용도 함께 남겨, 서버의 설정이 바뀌어도 그대로다 |
| 4 | `VerificationQueue`, `VerificationRunner` | 사람이 맡긴 확인을 하나씩 꺼내, 기준 branch의 최신 commit에서 모든 검증을 작업과 같은 container로 실행한다. agent를 실행하지 않고, 저장소에 아무것도 쓰지 않는다. 하나가 실패하면 거기서 멈춘다 |
| 5 | `ProjectActivator` | 마지막 설정의 마지막 확인이 성공했으면 그 설정으로 일을 맡는다. GitHub의 시각을 먼저 읽어, 그 뒤에 쓴 댓글에만 움직인다. 읽지 못하면 활성화하지 않는다. 확인을 맡길 때 통과하면 시작하라고 했으면(화면의 "시작", API의 `activate`) 확인이 통과한 뒤 저절로 한다 |

- 쓰고 있는 프로젝트의 새 설정을 확인하는 동안에도 전의 설정으로 일을 계속한다. 확인이 성공해야 바뀐다. 시킨 사람은 `project_verification.activate_by`에 남는다. 그사이 멈췄거나, 막혔거나, 더 새 설정을 저장했으면 저절로 바꾸지 않는다. GitHub에 닿지 않아 하지 못했으면 화면에 시작하는 버튼이 남는다. 달라진 것은 `SettingsChange`가 두 버전에서 바로 계산한다. 저장하지 않는다.
- 더 새 설정의 확인을 맡기면 전의 것은 `CANCELED`가 된다. 끝난 확인은 DB가 다시 바꾸지 못하게 막아(`VerificationRepository.end`), 늦게 나온 결과는 버린다.
- 확인하다가 서버가 멈추면 다시 켤 때 `INTERRUPTED`로 끝낸다. 다시 실행하지 않는다. 기다리던 것은 켠 뒤에 이어서 한다.
- 확인은 작업의 자리와 상관없이 하나가 따로 돈다. container 하나의 memory(`ade.container.memory`)가 더 든다. 자원의 예산은 쓰지 않는다.
- 확인의 작업 공간은 `<작업 폴더>/verifications/<확인 id>`다. 끝나면 지우고, 끊겨서 남은 것은 다음 확인이 지운다.
- 막힌 프로젝트는 권한을 되찾아도 저절로 풀지 않는다. 사람이 `recheck`를 부르면 `ProjectRechecker`가 그 설치를 GitHub에 다시 맞춘 뒤(`InstallationSynchronizer`), 볼 수 있을 때만 푼다. 설치 전체를 맞추므로 같은 설치의 다른 프로젝트도 함께 막힌다. 화면은 누르기 전에 그 범위를, 누른 뒤에 결과를 보여 준다(`RecheckReader`, [#241](https://github.com/tlswltjq/spring-ade/issues/241)). 결과는 따로 저장하지 않는다. 확인하는 동안 `project_audit`에 적은 기록의 범위를 주소(`rechecked`)에 두고, 보는 사람의 workspace에 있는 프로젝트의 것만 찾는다. 그래서 새로 고쳐도 남고, 주소를 고쳐도 남의 것은 나오지 않는다. 다른 workspace의 프로젝트가 함께 막힐 수 있어도 알리지 않는다.

## 코드의 배치

| 폴더 | 맡은 것 |
| --- | --- |
| `api/ui` | 현황 화면. controller가 `application`의 값을 화면의 글(`TaskListPage` 등)로 바꾸고, `src/main/resources/templates/ui`의 HTML이 그린다. CSS와 JavaScript는 `static/ui`에 있다 |
| `api` | HTTP 요청과 정해진 시간을 받아 기능을 부른다. 누구의 요청인지도 여기서 본다. `local`은 `LocalRequestFilter`, `app`은 `AppRequestFilter`와 `LoginSecurity`다. 오류를 응답으로 바꾼다(`ErrorCode`, `ApiExceptionHandler`) |
| `application` | 기능 하나에 class 하나. 공개 메서드는 `execute`뿐이다. 무엇을 어떤 순서로 하는지만 적는다 |
| `domain` | 단계마다의 규칙과 값, 바깥을 부르는 interface |
| `storage` | DB, Docker, git, GitHub, 모델 API. DB는 `domain`이 Repository class를 바로 쓰고, 나머지는 `domain`에 있는 interface의 구현이다 |
| `preflight` | 서버를 켜기 전에 따로 돌리는 점검. 서버는 이 폴더를 참조하지 않는다 |
| `cli` | 서버에 설치한 `ade` 명령이 실행하는 프로그램입니다. 작업 대기열 조회(`sudo ade queue`)와 할 일 조회(`sudo ade inbox`)가 있습니다. 서버를 거치지 않고 DB를 읽기만 하며, 화면과 같은 조회 코드(`domain`, `storage`)와 문구(`api/ui`)를 씁니다. 할 일 조회는 화면이 쓰는 `InboxReader`와 그것이 참조하는 bean, DB 연결만 Spring으로 만들어 실행합니다. worker, 화면, Flyway는 만들지 않고 DB에는 읽기 전용으로 연결합니다. 서버는 이 폴더를 참조하지 않습니다 |

위에서 아래로만, 건너뛰지 않고 참조한다. `api`는 `application`만 부른다. 값과 예외(`Task`, `AgentProfile` 등)는 `domain`에 있고 어디서나 쓴다. `LayerRulesTest`가 어긴 것을 찾는다. 설정은 `AdeProperties`가 읽고, `AdeConfiguration`이 `domain`의 값으로 바꾼다.

저장소의 나머지는 이렇다. `src/demo`는 체험과 테스트가 함께 쓰는 가짜 GitHub, `demo`는 [체험](guide.md#체험하기)의 구성과 가짜 agent, `docker/agent`는 agent의 image, `docker/proxy`는 밖으로 나가도 되는 주소, `src/main/resources/db/migration`은 table이다.

### 로그인이 있는 서버

`ade.mode=app`일 때만 있는 bean에는 `@ConditionalOnAppMode`를 붙인다. `local`에는 Spring Security의 filter가 하나도 없다(`AdeApplication`이 자동 설정을 뺐다).

1. `AppRequestFilter`가 `Host`를 `ade.app.base-url`과 견주고 보안 header를 붙인다.
2. `LoginSecurity`가 session과 CSRF token을 본다. 로그인하지 않아도 되는 주소는 여기에만 적는다.
3. GitHub에서 돌아오면 `GitHubLogin`이 `LogIn`을 불러 운영자인지 확인하고, 사람과 workspace를 적는다(`ViewerRegistrar`).
4. controller는 `Viewer`와 `UserToken`을 parameter로 받는다(`CurrentViewer`). token은 `SessionViewerSource`가 session에서 꺼내고, 기한이 다 됐으면 새로 받는다.

App의 설치는 `InstallationPageController`가 일회용 값(state)을 만들어 GitHub로 보내고, 돌아오면 그 값과 사용자의 token으로 확인한 설치만 연결한다(`ConnectInstallation`). 주소에 온 설치의 id는 믿지 않는다.

다른 기능의 테스트는 `TestLogin`을 넣으면 로그인과 CSRF 없이 정한 사람으로 부른다. 로그인은 `LoginTest`가 본다.

## 주요 결정과 이유

| 결정 | 이유 | 버린 것 |
| --- | --- | --- |
| 서버 하나와 MySQL. 기다리는 줄도 table이다 ([#1](https://github.com/tlswltjq/spring-ade/issues/1)) | 작업의 상태와 줄이 한 트랜잭션에서 바뀐다. 둘이 어긋날 일이 없다 | Kafka, 실행 서버 분리. 필요해질 때 한다 |
| `RUNNING`인 시도와 분석이 곧 자원의 예약이다 ([PR 44](https://github.com/tlswltjq/spring-ade/pull/44)) | 예약을 따로 두면 시도가 끝났는데 자리가 돌아오지 않는 일이 생긴다 | 자리를 세는 별도의 값 |
| agent는 파일만 고친다. commit, push, PR은 서버가 한다 ([#1](https://github.com/tlswltjq/spring-ade/issues/1)) | 어디까지 했는지 서버가 안다. agent에 GitHub 권한을 주지 않는다 | agent가 PR까지 여는 것 |
| branch 이름에 작업 id를 쓰고, PR을 열기 전에 같은 branch의 PR을 찾는다 | push한 뒤 어디서 멈춰도 PR이 둘 생기지 않는다 | |
| PR의 상태는 작업의 상태와 따로 둔다. 1분마다 GitHub에 묻는다 ([#88](https://github.com/tlswltjq/spring-ade/issues/88)) | 실행이 끝난 것과 PR이 병합된 것은 다른 일이다. 서버가 이 컴퓨터에서만 들어 webhook은 닿지 않는다 | `task.status`에 병합을 더하기, webhook |
| 화면과 PR의 제목에 쓸 이슈의 제목은 따로 적어 둔다(`issue_title`) ([#204](https://github.com/tlswltjq/spring-ade/issues/204), [#308](https://github.com/tlswltjq/spring-ade/issues/308)) | 첫 화면은 5초마다 새로 고친다. 이슈의 화면을 열 때 읽은 것을 적고, 나머지만 worker가 읽는다 | 화면을 열 때마다 GitHub에서 읽기. 느리고 호출 한도를 쓴다. 작업에 두기. 이슈 하나에 작업이 여럿이면 제목이 서로 달라진다 |
| CI 실패와 댓글로 시킨 것은 새 작업이 아니라 PR을 연 작업이 다시 한다 ([#88](https://github.com/tlswltjq/spring-ade/issues/88), [#93](https://github.com/tlswltjq/spring-ade/issues/93)) | 예약, 취소, 복구, 검증을 같은 코드가 맡고, 작업 하나에 PR 하나가 그대로다 | 고치는 일을 새 작업으로 만들기 |
| 서버는 `main`이 아니라 최신 release로 올린다. release는 `main`의 CI가 통과한 뒤 별도의 workflow가 만든다 ([#321](https://github.com/tlswltjq/spring-ade/issues/321)) | 합친 뒤에 깨진 것이 서버에 올라가지 않고, 도는 버전에 이름이 생긴다. CI의 job으로 두면 release를 만들지 못한 것이 `main`의 CI 실패로 보여 ADE가 롤백 PR을 연다 | `main`을 그대로 받기. CI가 도는 동안의 것도 올라간다. 태그 하나를 옮기기. 무엇이 돌았는지 알 수 없다. 병합하면 서버에 저절로 올리기. 도는 작업이 끊길 때를 사람이 고르지 못한다 |
| 규칙에 맞는 PR은 서버가 병합한다. 저장소마다 맡기고 기본은 리뷰하지 않는다 ([#194](https://github.com/tlswltjq/spring-ade/issues/194)) | 사람이 모든 PR을 읽고 병합하면 사람이 줄의 끝이 된다. 작고 되돌리기 쉬운 것을 맡기고, 위험한 것에 사람의 시간을 쓴다. 기준 branch는 GitHub의 "Update branch"로 합쳐 서버가 commit을 만들지 않는다 | GitHub의 auto-merge. 보호 규칙이 있어야 하고 파일과 AI의 리뷰를 조건으로 쓸 수 없다. merge queue. 개인 저장소에서는 쓸 수 없다. 코드를 쓴 agent가 스스로 리뷰하기. 자기 실수를 다시 놓친다 |
| ADE가 연 PR과 외부 PR을 한 설정으로 리뷰하고 병합한다. 사람이 병합할 PR도 리뷰를 마친 뒤에 넘긴다 ([#380](https://github.com/tlswltjq/spring-ade/issues/380)) | 누가 만들었든 같은 기준으로 검사한다. 사람은 판정과 이유를 보고 정하고, 고칠 수 있는 문제는 넘기기 전에 고친다 | 설정을 둘로 두기. 외부 PR만 리뷰받고 ADE가 연 PR은 리뷰 없이 넘어가는 조합이 생긴다. 규칙에 걸리면 리뷰하지 않고 바로 넘기기. 비용은 덜 들지만 위험한 변경일수록 리뷰 없이 사람에게 간다 |
| 리뷰 결과를 알리기 전에 병합된 PR에는 결과를 댓글로 남기기만 한다 ([#444](https://github.com/tlswltjq/spring-ade/issues/444)) | 리뷰한 내용이 GitHub에 남아야 병합한 사람이 지적 사항을 알 수 있다. 병합을 막는 일은 GitHub의 필수 검사가 맡는다([#410](https://github.com/tlswltjq/spring-ade/issues/410)) | 병합을 되돌리거나 지적 사항을 이슈로 자동 등록하기. 사람이 결정한 병합을 ADE가 뒤집게 되고, 잘못된 지적도 이슈로 쌓인다 |
| 외부 PR은 코드를 고치거나 서버에서 실행하지 않는다 ([#323](https://github.com/tlswltjq/spring-ade/issues/323), [#325](https://github.com/tlswltjq/spring-ade/issues/325)) | 누가 어떤 도구로 만들었든 같은 기준으로 본다. 올린 쪽이 일하고 있는 branch에 서버가 commit을 더하면 서로 덮어쓴다. 남의 코드를 실행하지 않으면 서버를 지킬 것이 줄어든다 | 서버의 검증을 같이 돌리기. 준비 명령과 cache를 남의 코드와 나눠 쓰게 된다. ADE가 스스로 고치기. 누가 고치는 중인지 알 수 없다 |
| 병합 전 리뷰의 테스트는 서버가 실행하고 결과만 리뷰어에게 넘긴다 ([#274](https://github.com/tlswltjq/spring-ade/issues/274)) | PR의 코드가 자기를 병합할지 정하는 리뷰어를 바꾸지 못한다. 기준 branch를 합친 commit도 병합하기 전에 검증한다 | 리뷰어에게 테스트 명령을 허용하기. 필요한 테스트를 골라 돌릴 수 있지만, 리뷰가 문이 되지 못한다 |
| 병합 전 리뷰가 고칠 것만 적었으면 코드를 쓴 agent가 한 번 고치고 다시 리뷰받는다 ([#304](https://github.com/tlswltjq/spring-ade/issues/304)) | 빠뜨린 테스트나 놓친 경우까지 사람이 읽고 다시 시키면 사람이 줄의 끝이 된다. 로그인이나 결제, 방향처럼 사람이 정할 것은 그대로 넘긴다 | 통과할 때까지 고치기. 리뷰어를 설득하는 셈이 되고 끝이 없다. 리뷰어가 스스로 고치기. 자기가 고친 것을 자기가 통과시킨다 |
| 충돌한 PR은 사람이 `/ade`로 시키면 agent가 푼다. 기준 branch를 합친 merge commit 하나를 더한다 ([#171](https://github.com/tlswltjq/spring-ade/issues/171)) | 여러 작업을 함께 맡기면 같은 파일을 고친 PR이 충돌한다. merge commit은 PR의 commit을 고쳐 쓰지 않아, 사람이 더한 commit과 그 위의 댓글이 남는다 | rebase. 사람의 commit까지 다시 쓰고 force push해야 한다. 충돌하면 스스로 풀기. PR 하나를 병합할 때마다 남은 PR 수만큼 agent를 실행한다. Goal의 PR만 스스로 푼다. 시킬 사람을 기다리지 않아야 하고, 쓸 금액에 상한이 있다 |
| 경계는 Docker container와 proxy다 | 허용 명령의 목록은 agent의 실수를 줄일 뿐 막지는 못한다. 목록에 있는 `./gradlew`도 무엇이든 실행할 수 있다 | |
| proxy는 TLS를 풀지 않고, 부탁한 주소와 TLS에서 대는 이름(SNI)을 둘 다 본다 | 허용한 주소의 여럿이 CDN에 있다. CDN은 같은 IP에서 TLS의 이름을 보고 다른 고객의 사이트로도 답한다 | TLS를 풀어 주소 전체를 보기. agent의 token과 대화가 proxy에도 보이고, 도구마다 인증서를 넣어야 한다 |
| 언어는 저장소마다 적은 명령(`setup`)으로 설치한다. agent보다 먼저 따로 띄운 container에서 실행하고, 그 결과를 다음 작업이 쓴다 ([#152](https://github.com/tlswltjq/spring-ade/issues/152)) | 언어를 더할 때 ADE를 고치지 않아도 된다. agent의 container에는 root 권한과 밖으로 나가는 길이 없어 거기서는 설치할 수 없다 | 언어마다 image를 두기. 버전과 도구가 늘 때마다 image를 만들어야 한다. agent의 container에서 설치하기. 격리를 풀어야 하고, agent가 바꾼 도구를 다음 검증이 쓴다. 저장소의 파일에 적기. agent가 고칠 수 있다 |
| 허용한 주소(`allowed-hosts`)가 다르면 network와 proxy도 따로 둔다 | 쓰지 않는 라이브러리 저장소까지 열지 않는다. npm registry에는 남의 계정으로 글을 올릴 수 있다 | proxy 하나에 모두 열기. port로 나누기는 다른 저장소의 port로 연결하는 것을 막지 못한다 |
| 검증은 서버가 새 container에서 한다 ([#14](https://github.com/tlswltjq/spring-ade/issues/14)) | agent가 통과했다고 한 말과, agent가 만들어 둔 build 결과를 믿지 않는다. 받아 둔 Gradle과 의존성도 agent와 나눈다 | agent와 volume을 함께 쓰기. 받는 것은 한 번 줄지만, agent가 바꾼 Gradle이 테스트를 통과한 것으로 만들 수 있다 |
| 폴더 사이의 관계는 검증의 설정(`depends-on`)에 사람이 적는다 ([#163](https://github.com/tlswltjq/spring-ade/issues/163)) | 언어와 상관없이 되고, agent가 고칠 수 없다. 공통 library를 고치면 그것을 쓰는 서비스까지 PR 전에 검증한다 | Gradle의 `includeBuild`를 읽어 찾기. Gradle에만 되고, agent가 관계를 지우면 검증이 빠진다. 늘 모든 폴더를 검증하기. 폴더 하나만 고친 작업도 몇 배 오래 걸린다 |
| DB 테스트는 container 안에서 `mysqld`를 process로 띄워 돌린다. Testcontainers에는 Docker처럼 답하는 작은 서버를 보여 준다 ([#134](https://github.com/tlswltjq/spring-ade/issues/134)) | 대상 저장소의 테스트를 고치지 않고, container에 권한을 하나도 더하지 않는다 | 이 컴퓨터의 Docker socket, Docker-in-Docker. agent가 쓴 코드에 root를 주게 된다 |
| CLI를 직접 실행한다. ACP를 쓰지 않는다 ([#1](https://github.com/tlswltjq/spring-ade/issues/1)) | 한 번 맡기고 결과를 받는 일에는 실행 중의 대화가 필요 없다 | ACP |
| 이슈 분류는 도구와 작업 공간이 없는 Claude Code로 실행하고, 답은 정해진 형식만 받는다 ([#357](https://github.com/tlswltjq/spring-ade/issues/357)) | 누구나 쓸 수 있는 글을 읽는다. 글에 숨은 지시를 따르더라도 할 수 있는 일이 없어야 한다. 구독으로 실행하므로 API key가 필요 없다 | 이슈 분석처럼 API를 직접 부르기, 읽기 도구 주기 |
| 이슈 분류는 `task`가 아니라 별도의 table과 thread로 실행한다 ([#357](https://github.com/tlswltjq/spring-ade/issues/357)) | 작업 목록과 PR 화면에 섞이지 않는다. 작업이 길어져도 새 이슈의 분류가 밀리지 않는다 | `TaskKind`에 종류 추가 |
| Codex는 `exec`가 아니라 `app-server`로 부른다 ([#42](https://github.com/tlswltjq/spring-ade/issues/42)) | `exec`는 멈추면 쓴 token을 알려 주지 않아 금액 상한을 지킬 수 없다 | |
| ChatGPT 구독의 로그인은 서버의 폴더에만 두고, agent의 container에는 갱신 token을 뺀 사본만 넣는다. 사본은 Codex가 읽은 뒤 모델을 부르기 전에 서버가 지운다 ([#391](https://github.com/tlswltjq/spring-ade/issues/391)) | agent는 누가 쓴 글이든 읽고 명령을 실행한다. 갱신 token을 읽으면 구독을 계속 쓸 수 있다. 접근 token만 있으면 새더라도 만료까지만 쓴다 | 로그인 폴더를 그대로 mount하기. 환경 변수로 넘기기. Codex는 구독의 token을 환경 변수로 받지 않고, 받더라도 agent가 읽는다 |
| 로그인의 갱신은 agent와 별도로 띄운 container에서 Codex가 한다. 서버는 OpenAI의 로그인 서버를 직접 부르지 않고, agent의 proxy에는 그 주소를 열지 않는다 ([#391](https://github.com/tlswltjq/spring-ade/issues/391)) | 갱신하는 방법은 Codex의 것이고 바뀔 수 있다. 본인이 로그인한 Codex가 하는 일의 범위에 머문다 | 서버가 갱신을 직접 구현하기. agent의 container에서 갱신하게 두기 |
| Codex 실행 파일은 실행만 되고 읽을 수 없게 둔다 ([#391](https://github.com/tlswltjq/spring-ade/issues/391)) | 읽을 수 없는 파일로 뜬 process는 kernel이 memory와 환경 변수(`/proc/<pid>/mem`, `environ`)를 같은 사용자에게도 열어 주지 않는다. 접근 token은 Codex의 memory에만 남는다 | Codex를 다른 사용자로 띄우기. container에 권한을 더해야 한다 |
| 분석의 반복은 직접 만들고 Spring AI는 모델을 부르는 데만 쓴다 ([#47](https://github.com/tlswltjq/spring-ade/issues/47)) | 호출마다 상한을 보고, 멈춰도 쓴 양을 남긴다 | Spring AI의 도구 반복 |
| 밖에서 여는 주소는 `ade.app.base-url`만 믿는다. redirect는 경로로만 보낸다 ([#182](https://github.com/tlswltjq/spring-ade/issues/182)) | 서버는 `127.0.0.1`에서 듣고 HTTPS는 앞의 proxy가 맡는다. 요청에 적혀 온 주소를 믿으면 로그인의 콜백을 남의 주소로 보내게 할 수 있다 | `X-Forwarded-*`를 믿을 proxy의 목록. 잘못 적으면 주소를 속일 수 있다 |
| 사용자의 GitHub token은 session(memory)에만 둔다 ([#182](https://github.com/tlswltjq/spring-ade/issues/182)) | DB에 두면 암호화할 key도 관리해야 한다. 서버를 다시 켜면 다시 로그인하면 된다 | DB에 암호화해 두기 |
| 쓴 양을 모르면 예약한 금액을 모두 뺀다 ([#36](https://github.com/tlswltjq/spring-ade/issues/36)) | 예산을 넘기는 것보다 덜 쓰는 것이 낫다 | 모르면 0으로 세기 |

## 고칠 때 지켜야 할 것

테스트가 잡지 못할 수도 있는 것만 적는다.

- **작업의 상태는 `TaskMover`로만 바꾼다.** 취소를 받은 작업을 `CANCELED`로 끝내는 규칙이 여기에 있다. `task`를 직접 고치면 취소가 사라진다.
- **잠그는 순서는 작업, 프로젝트, Goal, 자원 순이고 자원끼리는 이름 순이다.** Goal을 잠근 채 작업을 잠그지 않는다. 자원을 여럿 잠그는 곳은 `ResourceReserver` 하나다. 순서가 다르면 worker 둘이 서로를 기다린다.
- **질문을 잠그기 전에 그 질문을 한 작업부터 잠근다.** 취소는 작업을 잠근 뒤 질문을 거둔다. `InquiryDesk.answer`가 거꾸로 잠그면 서로를 기다린다. 댓글의 답은 그보다 먼저 프로젝트를 잠근다(`ProjectGate.lockReady`). 작업을 꺼내는 쪽은 작업을 먼저 잠가 차례가 다르지만, 둘 다 프로젝트를 나눠 잠그므로 둘만으로는 기다리지 않는다. 그 사이에 프로젝트를 멈추거나 막는 것이 끼면 셋이 서로를 기다릴 수 있다. 이슈를 분류하다가 한 질문은 작업 대신 `issue_triage`의 행을 먼저 잠근다. 외부 PR 처리 방식을 바꾸는 쪽(`AutoMergeWriter.chooseOutside`)은 프로젝트를 잠근 뒤 승인 요청을 취소하므로, 승인 요청을 잠근 채 댓글을 저장하는 쪽(응답, 병합 완료)과 순서가 반대다. 이런 deadlock은 순서로 막지 않고 `RetryingTransaction`이 처음부터 다시 실행한다. `ProjectMover`, `AutoMergeWriter.chooseOutside`, `InquiryDesk.answer`가 쓴다. ADE가 1분마다 하는 일은 다음 차례에 다시 한다.
- **자원을 예약하는 트랜잭션은 READ COMMITTED다.** MySQL의 기본값이면 잠금을 기다리는 사이에 끝난 예약을 보지 못한다.
- **프로젝트를 바꾸는 트랜잭션은 다른 것을 읽기 전에 `ProjectRepository.lock`부터 부른다.** MySQL은 트랜잭션에서 처음 읽은 때의 값을 계속 보여 준다. 먼저 읽고 잠그면 기다리는 사이에 끝난 저장, 확인, 접수를 보지 못한다. 상태는 `ProjectMover`로만 바꾼다.
- **실행 환경은 쓰겠다고 DB에 적은 뒤에 준비한다.** `DockerEnvironments.removeUnused`는 하나를 지울 때마다 쓰는 곳이 생겼는지 다시 본다. 적기 전에 준비하면 container를 띄우기 전에 지워질 수 있다.
- **설치하는 명령(`setup`)은 서버의 설정과 코드(`BuiltInSetups`)에 있는 것만 쓴다.** root로 실행하고 밖으로 나가는 길도 막지 않는다. API와 저장소의 파일에서는 그 이름만 고를 수 있다.
- **오래 걸리는 일은 트랜잭션 밖에서 한다.** agent 실행, git, GitHub가 그렇다.
- **`Exception`을 잡으면 먼저 `rethrowIfInterrupted`를 부른다.** 서버가 멈추는 중이라는 뜻일 수 있다. 실패로 저장하면 다시 켰을 때 이어 가지 않는다.
- **git과 docker는 `ProcessBuilder`가 아니라 `CommandLine`으로 실행한다.** Ctrl+C는 서버가 띄운 명령도 끝낸다. `CommandLine`은 신호로 끝난 것을 실패와 구분한다. 오래 도는 agent와 검증은 `AgentLauncher`가 같은 일을 한다.
- **글을 DB, 로그, PR에 넣기 전에 인증 정보가 섞일 수 있는지 본다.** agent는 자기 token을 읽을 수 있다. agent의 출력은 `AgentStreams`가, 검증의 출력은 `ContainerCheckRunner`가 가린다. 바뀐 파일은 `GitWorkspaceManager.push`가 확인한다.
- **ChatGPT 로그인 폴더는 agent의 container에 mount하지 않는다.** agent에 넘기는 것은 `CodexLogin.forAgent`가 만든 사본뿐이고, `CodexSession`이 `turn/start`를 보내기 전에 지운다. 로그인 폴더를 여는 container는 갱신(`DockerCodexLoginRefresher`)과 로그인(`ade codex-login`)뿐이고, 둘 다 저장소의 글과 작업 공간을 받지 않는다. `docker/agent/Dockerfile`에서 Codex 실행 파일의 권한(`0111`)을 바꾸거나 `docker/proxy`에 `auth.openai.com`을 더하면 이 보호가 사라진다.
- **GitHub에 연결할 때는 저장소(`RepositoryRef`)를 대고 token을 받는다.** REST는 `GitHubApi.open`, git은 `GitClones.runRemote`가 부를 때마다 `GitHubCredentialProvider`에 묻는다. token이나 저장소의 이름을 들고 있으면, 바뀐 뒤에 옛것을 쓰거나 다른 저장소의 것을 쓴다.
- **권한을 잃은 프로젝트는 `ProjectBlocker`로 막는다.** 저장소를 다른 설치의 것으로 적기 전에 막아야 한다. 적은 뒤에는 옮겨진 것을 알 수 없다.
- **화면과 API의 새 기능은 먼저 `RecordAccess`나 `ProjectAccess`에 묻는다.** 묻지 않으면 남의 작업이 보인다. `Viewer?`가 null인 것은 `local`뿐이고, `app`에서 null이면 거절된다.
- **GitHub에 새로 쓰는 곳은 쓰기 바로 앞에서 `ProjectGate.isWritable`을 본다.** agent가 도는 사이에 권한을 잃었을 수 있다.
- **프로젝트를 잠그는 것은 작업을 넣거나 바꾸는 트랜잭션 안에서다.** 상태를 바꾸는 쪽은 작업을 잠그지 않는다. 막은 뒤 따로 취소한다(`ProjectBlocker`). 한 트랜잭션에서 둘 다 하면 worker와 서로를 기다린다.
- **밖으로 알려 주는 주소는 요청에서 만들지 않는다.** proxy 뒤의 서버가 아는 자기 주소는 `http`다. 절대 주소가 필요하면 `SiteAddress`를 쓰고, redirect는 경로로만 한다.
- **화면의 form에는 `action`이 아니라 `th:action`을 쓴다.** `action`으로 적은 form에는 CSRF token이 들어가지 않아 `app`에서만 403이 난다. 바꾸는 일은 GET으로 만들지 않는다.
- **이미 적용한 migration은 고치지 않는다.** 새 번호의 파일을 더한다.
- **프로젝트의 것을 읽거나 바꾸기 전에 `ProjectAccess`를 거친다.** 화면과 API가 받은 id를 Repository에 바로 넘기면 다른 사람의 것이 보인다. 없는 것과 남의 것은 똑같이 404다.
- **프로젝트에 일을 맡기는 요청은 `ProjectWorkSubmitter`를 거친다.** 요청의 key(`submission_key`)를 접수와 한 트랜잭션에서 적는다. 나누면 두 번 접수하거나, 접수하지 않은 것을 했다고 답한다.
- **사람이 맡기는 새 작업은 저장한 바로 뒤에, 같은 트랜잭션에서 `WorkOverlaps`로 겹치는 일을 본다.** 화면과 API, 댓글이 따로 판단하면 어느 한 곳에서 모르는 사이에 PR이 둘이 된다. 화면이 보내는 것은 "확인했다"가 아니라 보여 준 일의 id와 그때의 상태다. 그래야 화면을 연 뒤에 생기거나 PR을 연 것을 서버가 알아챈다. `ProjectGate.lockSubmissions`가 프로젝트마다 접수를 하나로 줄 세워, 함께 온 요청도 서로를 본다.

## 자주 고칠 곳

| 하고 싶은 것 | 고칠 곳 | 함께 볼 것 |
| --- | --- | --- |
| 저장소, 검증 명령, 자원 | `ade-local.yml` | 고친 뒤 `./gradlew preflight`를 돌리고 서버를 다시 켠다 |
| 함께 실행하는 수 | `ade-local.yml`의 `ade.worker.concurrency`와 API key 자원의 `concurrency` | 둘 다 올려야 한다. 구독은 늘 하나다. memory는 `ade.container.memory`만큼씩 더 든다 |
| 모델, 역할, 도구, 시간과 금액의 상한 | 화면의 `/ui/agents/<이름>/edit`, 또는 `PUT /agents/<이름>` | 화면에는 지금의 값이 채워져 있다. API에서 적지 않은 값은 앞의 버전이 아니라 기본값이 되므로, 바꾸지 않을 값도 모두 다시 적는다 |
| agent에게 하는 말 | `PromptWriter` | `PromptWriterTest` |
| PR의 제목과 본문 | `PullRequestWriter` | 이슈를 닫는 단어를 지우고 `@` 뒤에 보이지 않는 글자를 넣는 부분은 남긴다. 빼면 이슈가 닫히거나 모르는 사람에게 알림이 간다 |
| 지시를 적는 칸, 목표 화면 | `GoalPages`, `GoalPageController`, `templates/ui/goal.html`. 적는 칸은 `project.html`에 있다 | `GoalPageTest`. 질문의 답은 `InquiryPageController`가 받는다 |
| 모델의 가격 | `application.yml`의 `ade.model-prices` | 가격이 틀리면 예산도 틀린다. Claude Code는 스스로 계산하므로 해당하지 않는다 |
| 실행기가 어떤 구독이나 API key를 쓸지 | `AgentExecutor.resourceTypes` | 적은 차례에서 등록한 첫 자원을 쓴다. 쓸 수 없는 때는 `ResourceState.findObstacle`이 정한다 |
| 자동으로 다시 할 실패의 종류 | `AttemptRunner.run`의 `when` | 지금은 사용 한도만 다시 기다린다. 횟수의 상한이 없으므로 더할 때 함께 정한다 |
| Claude Code나 Codex의 버전 | `docker/agent/Dockerfile` | image를 다시 만들고 `./gradlew containerTest`. 출력의 형식이 바뀌면 `ClaudeOutput`이나 `CodexSession`을 고친다 |
| 테스트가 띄울 수 있는 DB | `docker/agent/test-database`. MySQL의 버전은 `docker/agent/Dockerfile` | image를 다시 만들고 `./gradlew containerTest`. `TestDatabasesTest`가 진짜 Testcontainers로 확인한다. Testcontainers가 새로 부르는 API가 있으면 container의 `/tmp/ade-test-databases.log`에 501로 남는다 |
| 저장소의 언어와 도구, 연결할 주소 | 고칠 코드가 없다. `ade.repositories`의 `setup`과 `allowed-hosts`에 적는다 | 설치하는 순서는 `docker/agent/setup/run.sh`, image와 proxy를 만들고 지우는 것은 `DockerEnvironments`다. mise의 버전은 `docker/agent/setup/bin/mise`에 있다. 고치면 `DockerEnvironmentsTest`를 돌린다 |
| 저장소를 등록하는 방법, GitHub의 token | `ProjectCatalog`, `GitHubCredentialProvider`의 구현. 설정 파일의 것은 `LocalProjectCatalog`와 `FixedCredentialProvider`, app의 것은 `DatabaseProjectCatalog`와 `AppCredentialProvider`다([#181](https://github.com/tlswltjq/spring-ade/issues/181)) | 새 일을 맡는 저장소와, 이미 접수한 일이 따를 설정은 다를 수 있어 따로 묻는다 |
| GitHub App이 받을 권한 | `GitHubApp.PERMISSIONS`와 GitHub의 App 설정 | 둘이 같아야 한다. 여기에만 더하면 GitHub가 token을 주지 않는다(422). 설치한 계정마다 새 권한을 승인해야 한다 |
| 프로젝트가 고를 수 있는 실행 환경 | `ade-local.yml`의 `ade.setup-profiles`. 적지 않아도 있는 것은 `BuiltInSetups` | 고친 뒤 서버를 다시 켜고, 프로젝트의 설정을 다시 저장해 확인해야 적용된다 |
| 서버가 스스로 등록하는 기본 에이전트의 모델과 상한 | `StarterAgents` | 이미 등록한 서버에는 적용되지 않는다. 사용 설명서의 "기본 에이전트"도 고친다 |
| 등록할 때 제안하는 설정 | `SettingsSuggester` | `SaveProjectSettingsTest`. 저장소의 파일은 읽기만 한다 |
| 아무것도 적지 않은 저장소가 연결할 수 있는 주소 | `docker/proxy/allowed-hosts.txt` | `docker compose -f docker/compose.yml restart proxy`를 해야 적용된다. `docker logs ade-proxy`에서 `TCP_DENIED`와 `terminate`가 막은 것이다 |
| 새 실행기 | `AgentExecutor`에 값을 더하고 `AgentRunner`를 구현해 `CliAgentRunner`에 넣는다 | `docker/agent/Dockerfile`에 CLI를, `allowed-hosts.txt`와 `model-hosts.txt`에 API의 주소를 더한다. 도구의 표기는 `AgentExecutor.supports`, 구독이나 key의 종류는 `ResourceType`, 켜기 전의 점검은 `preflight`의 `ContainerProbe.kt`에 있는 `AgentCli`다. `CodexCliAgentRunner`와 그 테스트가 본보기다 |
| 분석이 쓰는 말과 도구 | `IssueAnalyzer`, `AnalysisTools` | 도구를 더하면 `AnalysisToolNames`에도 넣고 에이전트를 다시 등록한다. 등록할 때의 도구 목록이 저장되어 있다. 고친 뒤 사용 설명서의 "평가"대로 앞뒤를 비교한다 |
| 화면의 글과 모양 | `api/ui`의 class, `templates/ui`, `static/ui/style.css` | 화면에 HTML을 그대로 넣는 `th:utext`는 쓰지 않는다. agent의 글이 실행된다. 화면에 바로 적은 `style`과 `script`는 보안 header의 정책(`writeSecurityHeaders`)이 막는다. 설치한 서버에서는 글자 browser(`sudo ade ui`)로 보므로, 버튼은 form 안에 두고 JavaScript가 없어도 되게 한다 |
| 작업이 누구 차례인지, 무엇을 할 일로 세는지 | `Turn`에 값을, `TurnSql.rulesOf`에 조건을 더한다. 끝난 작업에도 있을 수 있는 것이면 `TurnSql`의 `LIVE`에서도 찾는다. 글은 `TurnText`와 `NowDetail` | `TurnTest`. 메뉴, 첫 화면, 할 일, 작업 하나가 모두 이것을 읽는다. 화면마다 따로 정하지 않는다 |
| 자동 병합의 규칙 | 저장소의 것은 화면. 처음에 채워 둘 값은 `AutoMergePolicy.DEFAULT`, 뺄 수 없는 것은 `AutoMergeRules`, 리뷰에 하는 말은 `MergeReviewPromptWriter` | `AutoMergeRulesTest`, `AutoMergeTest`. 병합하는 조건을 줄이면 사람이 읽지 않은 코드가 늘어난다 |
| 이슈 자동 처리의 설정과 화면 | 설정을 저장하는 조건은 `IssueFlowWriter`, 켤 수 없는 이유와 화면에 필요한 값은 `IssueFlowReader`, 문구는 `IssueFlowPage`와 `templates/ui/project-triage.html`. 저장은 `IssueFlowRepository`(설정), `IssueTriageRepository`(이슈마다의 분류), `IssueAssignmentRepository`(라벨로 맡긴 이슈) | `IssueFlowPageTest`, `ProjectApiTest`. 24시간에 분류하는 이슈의 수는 `ade.triage.per-day`(`TriageLimits`)다. 분류한 이유는 외부인의 이슈를 읽고 모델이 쓴 글이라 `th:text`로만 보여 준다 |
| 프로젝트의 화면 | `api/ui`의 `Project`로 시작하는 class, `templates/ui/project*.html` | 다음에 할 일의 문구는 `ProjectOverviewPage`, 작업이나 분석을 맡길 수 있는지는 `WorkReadinessReader`가 판단하고 그 이유와 갈 곳은 `ProjectHead.kt`의 `messageOf`와 `linkOf`를 모든 화면이 함께 쓴다. 거절된 이유를 화면의 말로 바꾸는 것은 `ProjectRejection`이다. 작업과 분석의 표는 `tasks.html`, `analyses.html`의 것을 함께 쓴다 |
| 작업 중에 발견한 문제를 적는 기준과 개수 | `FindingPromptWriter`, 개수는 `FindingRecorder.MAX_PER_TASK` | `FindingTest`. 같은 이슈를 가리는 기준은 `IssueDraft.keyOf`와 `IssueFiler.compare`(`IssueFilerTest`) |
| 지시를 나누는 방법, 물어볼 때 | `GoalPlanPromptWriter`, `GoalStepChooser`. 상한의 기본값은 `AdeProperties.Goal` | `AdvanceGoalsTest`, `GoalPlanReaderTest`, `GoalEndToEndTest`. 답의 모양을 바꾸면 `GoalPlanReader`도 고친다. 새로 묻는 까닭은 `GoalObstacle`에 더하고, 계속하라는 답을 받았을 때 막던 것을 치우는 일을 `GoalAdvancer.carryOn`에 넣는다. 빠뜨리면 같은 것을 다시 묻는다 |
| 새 API | `api`의 controller와 `application`의 class 하나 | 새 예외는 `ErrorCode`에 더하고 `ErrorCode.of`에 이어 준다. 잊으면 500이 된다. 화면도 여기의 문구를 쓴다 |

## Claude가 대신 정한 것

아래는 사용자가 하나씩 고른 것이 아니다. 맡긴 범위에서 Claude가 정했고 언제든 바꿀 수 있다. 바꾸면 해당 이슈에 새 댓글로 남긴다.

직접 고른 것은 이렇다. [#1](https://github.com/tlswltjq/spring-ade/issues/1)의 여섯 가지, agent를 container에서 실행하는 것, 작업 하나에 PR 하나, 네 단계로 나눈 순서, CLI를 직접 실행하는 것이다. 이 가운데 #1의 6번(서버가 멈춘 작업은 실패로 표시만 한다)은 2단계([#27](https://github.com/tlswltjq/spring-ade/issues/27))에서 이어 가는 것으로 바뀌었다.

### 먼저 다시 볼 만한 것

돈, 안전, 쓰는 느낌에 바로 영향을 준다.

| 정한 것 | 바꾸고 싶어질 때 | 바꿀 곳 | 비용 |
| --- | --- | --- | --- |
| 구독의 한도 가운데 하나라도 90%를 넘으면 그 구독 전체를 쉰다. 모델 하나에만 걸린 한도여도 그렇다 ([#36](https://github.com/tlswltjq/spring-ade/issues/36)의 4번, [PR 54](https://github.com/tlswltjq/spring-ade/pull/54)) | 다른 모델은 쓸 수 있는데 쉬는 일이 잦을 때 | 비율은 자원의 `max-utilization`. 모델마다 나누는 것은 `ResourceState`와 `ResourceRepository.findLastLimit` | 비율은 설정, 나누는 것은 중간 |
| 자동으로 다시 하는 것은 서버가 멈춘 것, GitHub나 DB, 라이브러리를 받는 곳에 닿지 않은 것, 사용 한도, 검증 실패, PR의 CI 실패, 병합 전 리뷰의 지적 한 번, 목표의 PR의 충돌뿐이다. 댓글로 시킨 것은 사람이 시작한 것이다. agent의 오류와 시간, 금액의 상한은 사람이 `retry`한다. 병합 전 리뷰는 사람이 다시 시킬 수 없어, 금액의 상한이 아니면 한 번 더 한다([#285](https://github.com/tlswltjq/spring-ade/issues/285)) ([#27](https://github.com/tlswltjq/spring-ade/issues/27)의 2번, [#36](https://github.com/tlswltjq/spring-ade/issues/36)의 6번) | agent의 오류도 스스로 다시 하게 하고 싶을 때 | `AttemptRunner` | 중간 |
| PR을 열기 전의 검증이 실패하면 2번까지 스스로 이어서 고친다. CI 실패를 고친 횟수와 따로 센다. PR을 열고 CI를 통과할 때까지 agent를 가장 많으면 다섯 번(처음, 검증 두 번, CI 두 번) 실행한다. 병합 전 리뷰와 그 지적을 고치는 것, 충돌을 푸는 것은 따로다 ([#167](https://github.com/tlswltjq/spring-ade/issues/167)) | token을 많이 쓰거나, 두 번으로 모자랄 때 | 횟수는 `ade.worker.max-fixes`. CI와 다른 횟수로 하려면 `FixPolicy`에 값을 더한다. 세는 곳은 `FailedCheckRecorder` | 낮다 |
| 지시 하나는 다섯 바퀴, 이슈 20개, 추정 30달러까지다. 닿으면 묻고, 더 하라면 같은 만큼 는다 ([#210](https://github.com/tlswltjq/spring-ade/issues/210)) | 자주 묻거나, 묻기 전에 너무 많이 쓸 때 | `ade.goal`의 `max-rounds`, `max-issues`, `budget-usd` | 없다 |
| 지시를 바꾸면 하던 이슈를 모두 멈추지 않고, 이어 갈지 그만둘지 나누는 agent가 정한다. 그만둔 PR은 서버가 닫고, 병합한 것은 되돌리지 않는다. 20번까지 바꾼다 ([#289](https://github.com/tlswltjq/spring-ade/issues/289)) | 맞는 일까지 그만두거나, 어긋난 일을 이어 갈 때 | 하는 말은 `GoalPlanPromptWriter.stops`, 횟수는 `GoalReviser` | 낮다 |
| 작업 중에 발견한, 맡은 일과 관계없는 문제는 고치지 않고 GitHub 이슈로 등록한다. 작업 하나에서 3개까지이고, 제목이 같은 열린 이슈가 있으면 등록하지 않는다 ([#360](https://github.com/tlswltjq/spring-ade/issues/360)) | 등록된 이슈의 대부분을 그냥 닫거나, 제목만 다른 이슈가 자주 겹칠 때 | 기준은 `FindingPromptWriter`, 개수는 `FindingRecorder` | 낮다 |
| 이슈에서 목표를 시작하면 그 이슈를 그대로 쓰고, 지시는 시작할 때의 글로 고정한다. 운영자가 쓴 이슈만 받고, 멈추면 이슈를 열어 둔다 ([#302](https://github.com/tlswltjq/spring-ade/issues/302)) | 본문을 고치면 따라 바뀌기를 바라거나, 남이 쓴 이슈도 맡기고 싶을 때 | `GoalIssueStarter`, 닫는 것은 `Goal.closesIssue` | 낮다 |
| 자동 병합 범위의 기본값은 문서 파일만 바꾼 T1이다. 목표를 시작해도 자동 병합을 켜지 않는다 ([#377](https://github.com/tlswltjq/spring-ade/issues/377)) | 리뷰를 믿을 만해 사람이 승인하는 PR을 줄이고 싶을 때 | 프로젝트의 자동 병합 화면. 기본값은 `MergeScope`, 문서로 보는 파일은 `AutoMergeRules` | 설정 |
| agent는 맡은 일 하나에서 3번까지 사람에게 묻고, 답을 끝없이 기다린다. 다 쓰고도 정하지 못했으면 `FAILED`다. 답을 듣고 이어 하는 것도 작업 하나의 금액에 넣는다 ([#212](https://github.com/tlswltjq/spring-ade/issues/212)) | 너무 자주 묻거나, 물어야 할 것을 스스로 정할 때 | 횟수는 `ade.worker.max-questions`, 묻는 기준은 `PromptWriter`. 세는 곳은 `InquiryRepository.countAsked` | 설정 |
| 외부 PR은 CI를 통과한 commit마다 한 번 리뷰한다. fork에서 보낸 것은 보지 않는다 ([#323](https://github.com/tlswltjq/spring-ade/issues/323)) | 조금씩 자주 push해 리뷰의 비용이 많이 들거나, 공개 저장소에서 남의 기여를 받을 때 | 때는 `OutsidePullRequestReviewer.judge`, 고르는 것은 `OutsidePullRequestFinder.mayReview` | 낮다. fork는 누구나 비용을 쓰게 할 수 있어 막을 것을 먼저 정해야 한다 |
| 외부 PR에서 사람이 정할 것은 최종 결정권자 한 사람이 정한다. 정하지 않으면 저장소의 주인이고, 한 번의 답으로 병합한다 ([#325](https://github.com/tlswltjq/spring-ade/issues/325)) | 여럿이 승인해야 하거나, 폴더마다 정하는 사람이 다를 때 | 누구인지는 `DecisionMakers`, 언제 묻는지는 `OutsidePullRequestReviewer.judge`와 `approve` | 보통. 답할 사람을 여럿 두려면 `inquiry.decider`를 바꿔야 한다 |
| T3과 T4는 코드가 맞아도 사람이 정한다. 목표의 PR과 `ade` 라벨로 맡긴 이슈의 PR도 같다 ([#327](https://github.com/tlswltjq/spring-ade/issues/327), [#377](https://github.com/tlswltjq/spring-ade/issues/377)) | 사람에게 오는 PR이 대부분 그대로 병합될 때 | 가르는 선은 `MergeGrade.needsPerson` | 낮다 |
| 자동 병합은 파일 10개, 300줄까지이고, 넘으면 심층 리뷰를 한 번 더 한다. 어떤 파일을 사람에게 넘길지는 이름으로 가린다. 어디까지 맡길지는 사람이 저장소마다 정한다 ([#194](https://github.com/tlswltjq/spring-ade/issues/194)) | 넘어오는 PR이 너무 많거나, 병합한 것에서 문제가 자주 날 때 | 프로젝트의 자동 병합 화면. 기본값은 `AutoMergePolicy.DEFAULT` | 설정 |
| 스스로 병합한 뒤 기준 branch의 CI가 실패하면 그 프로젝트의 자동 병합만 멈추고 롤백 PR을 연다. 롤백 PR은 병합하지 않는다 ([#196](https://github.com/tlswltjq/spring-ade/issues/196)) | 우연한 실패로 자주 멈추거나, 되돌리는 것까지 맡기고 싶을 때 | `MergeWatcher`. 기다리는 시간은 그 아래의 상수 | 낮다 |
| 이슈 자동 분류는 프로젝트마다 24시간에 30개까지, 이슈 하나에 추정 0.50달러까지다. 외부인의 이슈는 그 절반까지만 쓴다. 중복이거나 필요 없는 이슈로 판단해도 닫지 않는다 ([#357](https://github.com/tlswltjq/spring-ade/issues/357)) | 이슈가 많이 등록되어 분류가 밀리거나, 분류 결과를 믿을 만해 이슈까지 닫게 하고 싶을 때 | 하루 상한은 설정 `ade.triage.per-day`, 나머지는 `TriageClaimer`, `TriageLimits`, `TriageLabeler` | 작음 |
| `needs-human` 라벨을 떼면 질문한 뒤에 쓴 댓글을 답으로 읽는다. 댓글이 없으면 2분 뒤에 라벨을 뗀 사람을 담당자로 지정해 넘기고, T1 이슈만 추천한 선택지로 진행한다 ([#362](https://github.com/tlswltjq/spring-ade/issues/362)) | 라벨을 실수로 떼어 작업이 취소되는 일이 잦거나, 추천대로 진행할 범위를 T2까지 넓힐 때 | 기다리는 시간과 답할 수 있는 사람은 `LabelAnswerer`, 추천대로 진행할 범위는 `UnansweredRemoval`, 넘기는 것은 `IssueHandover`, 댓글을 읽는 규칙은 `WrittenAnswer` | 작음 |
| 사람에게 묻지 않고 시작하는 것은 쓰기 권한이 있는 사람이 등록한 T1, T2 이슈까지다. 저장소에 `INTENT.md`가 있으면 T2에는 사람이 쓰거나 승인한 완료 조건이 있어야 한다([#379](https://github.com/tlswltjq/spring-ade/issues/379)). 나머지는 사람이 `ade` 라벨을 붙여야 시작한다. 시작을 기다리는 작업은 프로젝트마다 하나다 ([#358](https://github.com/tlswltjq/spring-ade/issues/358)) | 분류와 PR의 품질을 믿을 만해 큰 이슈까지 맡기고 싶을 때 | `TriageLabeler`의 `mayStartAlone`과 `AssignmentStarter` | 작음 |
| 작업 하나에 쓰는 추정 비용의 합은 5달러까지다. 스스로 고치는 실행을 모두 더하고, 사람이 `retry`하거나 PR의 댓글로 시키면 새로 센다. 서버가 강제로 꺼져 쓴 양을 모르는 시도는 세지 않는다 ([#169](https://github.com/tlswltjq/spring-ade/issues/169)) | 어려운 작업이 자꾸 상한에서 멈출 때 | 금액은 `ade.worker.task-budget-usd`. 세는 곳은 `TaskClaimer`와 `TaskBudget`, 새로 세는 곳은 `TaskRetrier`와 `FixStarter` | 설정 |
| GitHub나 DB, 라이브러리를 받는 곳에 닿지 않으면 worker가 작업을 쥔 채 2시간까지 기다린다. push하기 전의 검증을 기다릴 때가 아니면 그 자원의 자리도 쥔다 ([#136](https://github.com/tlswltjq/spring-ade/issues/136)) | 저장소를 여러 곳의 GitHub에 두어, 하나가 안 돼도 다른 작업을 할 수 있을 때 | 시간은 `ade.worker.outage-limit`. `QUEUED`로 돌리는 것은 `AttemptRunner`와 `TaskClaimer` | 시간은 설정, 돌리는 것은 중간 |
| 디스크에 5GB보다 적게 남으면 새 작업과 분석을 시작하지 않는다. 실행하던 것은 끝까지 한다 ([#145](https://github.com/tlswltjq/spring-ade/issues/145)) | 저장소가 커서 작업 하나가 5GB보다 많이 쓸 때 | 크기는 `ade.worker.min-free-disk`. 보는 곳은 `DiskGuard`를 부르는 `TaskClaimer`와 `AnalysisClaimer` | 설정 |
| 병합 전 리뷰의 지적은 한 번만 스스로 고친다. `ade.worker.max-fixes`가 0이면 고치지 않는다 ([#304](https://github.com/tlswltjq/spring-ade/issues/304)) | 한 번 더 고치면 될 것이 자주 넘어오거나, 사람이 볼 것까지 고칠 때 | 횟수는 `AutoMergeJudge.findUnfixable`, 고칠 것과 넘길 것을 가르는 말은 `MergeReviewPromptWriter` | 낮다 |
| PR 하나에서 CI 실패를 2번까지 스스로 고친다. 댓글로 시키면 다시 센다 ([#88](https://github.com/tlswltjq/spring-ade/issues/88)) | token을 많이 쓰거나, 두 번으로 모자랄 때 | 횟수는 `ade.worker.max-fixes`. 다른 CI 서비스를 보려면 `CiRuns`의 구현을 더한다 | 낮다 |
| 저장소에 권한이 있는 사람이 `/ade`로 시작하는 글을 쓰면 횟수의 상한 없이 agent를 실행한다. 받았다는 표시는 하지 않고 끝나면 댓글로 답한다 ([#93](https://github.com/tlswltjq/spring-ade/issues/93)) | 다른 말로 시키고 싶거나, 함께 쓰는 사람이 많아 token이 걱정될 때 | `Remark`, `ReviewFixStarter` | 낮다 |
| 바뀐 파일에 맞는 검증이 하나도 없으면, 검증 없이 PR을 열고 본문에 그렇게 적는다. 일부 폴더에만 맞으면 그 검증만 하고, 나머지는 본문에 따로 적지 않는다 | 검증 없는 PR을 받고 싶지 않을 때 | `ChangeVerifier`, `PullRequestWriter`. 검증을 `"."`에 적으면 무엇이 바뀌어도 실행된다 | 낮다 |
| 저장소에 권한이 있는 사람(owner, member, collaborator)의 이슈만 맡고, 그 사람들의 댓글만 agent에 보여 준다 | 다른 사람이 쓴 이슈도 맡기고 싶을 때 | `Issue.kt`. 공개 저장소에서는 아무나 agent에게 말할 수 있게 된다 | 낮다. 위험은 크다 |
| `local`에는 서버의 API와 화면에 로그인이 없다. 이 컴퓨터에서만 접속된다. 다른 사이트의 화면에서 온 요청은 막는다 ([#103](https://github.com/tlswltjq/spring-ade/issues/103)) | 다른 기기에서 쓰고 싶을 때는 `ade.mode: app`으로 켠다. 이 컴퓨터에서 도는 다른 프로그램은 지금도 막지 못한다 | `LocalRequestFilter` | 중간 |
| 서버를 멈추면 하던 일을 기다리지 않고 바로 끊는다 ([#84](https://github.com/tlswltjq/spring-ade/issues/84)) | 거의 끝난 작업을 잃는 것이 아까울 때 | `WorkerScheduler.stop`과 Spring의 종료 대기 시간(기본 30초) | 중간 |
| 바뀐 내용이 100MB를 넘으면 push하지 않고 실패로 끝낸다 ([#111](https://github.com/tlswltjq/spring-ade/issues/111)) | 큰 파일을 다루는 저장소를 맡길 때. 살피는 동안 그 크기의 여섯 배까지 memory를 쓴다 | `GitWorkspaceManager.MAX_CHANGE_BYTES` | 낮다 |
| `ade` 아래에 모르는 이름이 있으면 서버가 뜨지 않는다 ([#112](https://github.com/tlswltjq/spring-ade/issues/112)) | 옛 버전의 설정 파일을 그대로 쓰고 싶을 때 | `UnknownSettings` | 낮다 |
| `ade` 아래의 시간과 크기를 단위 없이 적으면 서버가 뜨지 않는다. 0은 받는다 ([#287](https://github.com/tlswltjq/spring-ade/issues/287)) | 단위 없이 적은 예전 설정 파일을 그대로 쓰고 싶을 때. `outage-limit: 2`는 두 시간이 아니라 2ms로 읽힌다 | `UnitlessSettings` | 낮다 |
| 요청 본문에 모르는 이름이 있거나 정수 자리에 소수가 있으면 400이다 ([#113](https://github.com/tlswltjq/spring-ade/issues/113), [#287](https://github.com/tlswltjq/spring-ade/issues/287)) | 새 버전에 맞춘 도구로 옛 서버를 부를 때 | `RequestBodies` | 낮다 |

### 작업의 순서

| 정한 것 | 이유 | 바꿀 곳 |
| --- | --- | --- |
| 앞의 PR이 병합된 뒤에 시작한다. 열린 PR 위에 쌓지 않는다 ([#96](https://github.com/tlswltjq/spring-ade/issues/96)) | 앞의 PR을 고칠 때마다 뒤의 것이 어긋난다 | `TaskSql`. 바꾸는 비용이 크다 |
| 앞의 작업을 여럿 적을 수 있고, 모두 끝나야 시작한다. 새 작업은 이미 있는 작업만 적을 수 있고, 멈춘 작업을 대신할 때만 서로를 기다리게 되는지 거슬러 올라가 본다. 보는 사이에 순서가 바뀌지 않게, 접수(진행 중인 작업에 잇는 것도)와 다시 맡기기는 프로젝트마다 하나씩 한다(`ProjectGate.lockSubmissions`). `ade.mode=local`에는 잠글 행이 없어, 똑같은 때에 하면 서로를 기다리는 작업이 생길 수 있다 ([#225](https://github.com/tlswltjq/spring-ade/issues/225)) | 하나만 적게 하면 상관없는 둘도 한 줄로 이어야 해, 함께 할 수 있는 일을 차례로 한다 | `task_prior`, `Task.after`, `TaskSql`, `TaskSequencer` |
| PR이 닫혀도 기다리던 작업을 같은 이슈의 다른 작업에 스스로 잇지 않는다. 사람이 새로 맡기거나 다시 맡길 때만 잇는다(`TaskSequencer.follow`) | 나란히 맡긴 작업은 다른 일일 수 있어, 시킨 일이 병합된 적이 없는데 뒤의 작업을 시작하게 된다. 닫은 PR을 다시 열어 병합할 수도 있다. 대신 멈춘 것을 보인다. 목표의 작업이면 묻는다 | `Turn.BLOCKS`, `GoalProgressReader` |
| 앞의 작업이 실패해도 뒤의 작업은 기다린다 ([#96](https://github.com/tlswltjq/spring-ade/issues/96)). 화면에 멈춘 이유를 보인다 ([#171](https://github.com/tlswltjq/spring-ade/issues/171)) | 앞의 것을 다시 맡기면 이어진다 | `TaskClaimer`, 이유는 `PriorTaskReader` |
| 같은 파일을 고칠 작업들을 미리 막지 않는다. 충돌한 것을 알리고, 시키면 푼다 ([#171](https://github.com/tlswltjq/spring-ade/issues/171)) | 무엇을 고칠지는 agent가 실행된 뒤에야 안다 | `PullRequestTracker`, `ReviewFixStarter` |
| 열린 PR의 수를 막지 않는다 ([#171](https://github.com/tlswltjq/spring-ade/issues/171)) | 며칠 자리를 비워도 작업마다 PR이 하나다. 늘어나는 것은 맡긴 수까지다 | `TaskClaimer` |

### 화면

로그인을 뺀 것과 처음의 세 화면(작업, 작업 하나, 에이전트)은 사용자가 정했다. 나머지는 [#103](https://github.com/tlswltjq/spring-ade/issues/103)에, 이슈 분석의 화면은 [#122](https://github.com/tlswltjq/spring-ade/issues/122)에 있다.

| 정한 것 | 이유 | 바꿀 곳 |
| --- | --- | --- |
| 서버가 HTML을 그린다(Thymeleaf). 화면을 위한 별도의 build가 없다 | 만들고 관리할 것이 적다 | `api/ui`, `templates/ui` |
| 화면의 말은 메뉴와 버튼, 상태의 이름까지 한국어로 통일한다. 사용자가 정했고 영어로 두던 것([#207](https://github.com/tlswltjq/spring-ade/issues/207))을 대신한다 ([#251](https://github.com/tlswltjq/spring-ade/issues/251)) | 흔히 쓰는 짧은 말을 고르고 뜻을 풀어 쓴 이름은 만들지 않는다. GitHub, PR, CI, API key와 병합 방식의 이름은 그대로 둔다 | `templates/ui`, `api/ui`. 이름의 표는 #251에 있다 |
| 작업의 상태와 PR의 상태를 사람이 볼 일 다섯으로 묶는다 | `PR_OPENED`만으로는 검토할 것과 끝난 것을 가릴 수 없다 | `TaskStage`, `TaskBoardRepository`. 둘이 같아야 한다 |
| 다시 맡기기 전에 쓴 금액과 새 상한, 시작하는 곳, 기다리게 될 작업을 보여 준다. 누르는 횟수는 늘리지 않는다 ([#250](https://github.com/tlswltjq/spring-ade/issues/250)) | Retry는 금액을 새로 세고 뒤의 작업까지 움직이는데, 누르기 전에는 알 수 없었다. 저장하지 않고 실제로 할 때와 같은 판정으로 읽는다 | `RetryPreviewReader`, 글은 `RetryDetail`. 판정은 `TaskSequencer`의 `findFollowers`와 `WorkspaceManager`의 `hasResult`를 함께 쓴다 |
| 5초마다 화면을 통째로 다시 읽는다. 바뀔 때 보내 주지 않는다. 칸에 적거나 고르는 동안에는 쉰다 | 한 사람이 보는 화면이라 얻는 것이 적다. 적던 것이 사라지면 안 된다 | `refresh.js` |
| 작업 상세를 처음 열 때 어디서 왔는지(Referer) 보고 돌아갈 목록을 주소(`?back=`)에 적는다 ([#232](https://github.com/tlswltjq/spring-ade/issues/232)) | 작업을 여는 link마다 붙이지 않아도 된다. 주소에 있으므로 새로 고치거나 버튼을 누른 뒤에도 남고 JavaScript가 없어도 된다. 정한 화면의 주소만 받는다 | `ReturnLink`, `ScreenPath` |
| 분석을 시작하는 칸은 화면에 두지 않는다 ([#122](https://github.com/tlswltjq/spring-ade/issues/122)) | 일을 맡기는 곳은 GitHub다. 이슈의 댓글로 시작한다 | `AnalysisPageController`, `IssueRequestSubmitter` |
| 에이전트를 고치는 화면에서 도구를 비우면 거절한다. 기본값은 버튼으로 채우고, 저장하기 전에 늘고 주는 것을 보인다. 연 뒤에 새 버전이 생겼으면 저장하지 않는다 ([#242](https://github.com/tlswltjq/spring-ade/issues/242)) | 줄여 둔 권한이 빈칸이나 오래 열어 둔 화면으로 조용히 넓어지면 안 된다. API는 다르다. 적지 않은 값은 기본값이다 | `AgentForm`, `AgentPageController` |
| 에이전트는 서버에 하나씩이지만, 쓰는 곳과 기다리는 수는 보는 사람의 작업 공간만 보인다 ([#242](https://github.com/tlswltjq/spring-ade/issues/242)) | 다른 작업 공간의 저장소 이름이 새면 안 된다. 그래서 보이는 수가 서버 전체의 수보다 적을 수 있다 | `AgentReachReader` |
| 다만 `ade.mode=app`에는 이슈를 골라 작업과 분석을 맡기는 칸이 있다 ([#187](https://github.com/tlswltjq/spring-ade/issues/187)) | 서버 밖에서도 열 수 있고, 저장소를 가져온 사람이 첫 PR까지 browser만으로 가야 한다 | `ProjectWorkPageController` |
| 화면을 열 때마다 새 key를 form에 숨겨 둔다. 두 번 눌러도 한 번만 접수한다 ([#187](https://github.com/tlswltjq/spring-ade/issues/187)) | JavaScript 없이도 되어야 해서 버튼을 잠그는 것으로는 막지 못한다 | `ProjectWorkSubmitter`, `WorkInput` |
| 이미 맡긴 일과 겹칠 때만 그것을 보여 주고 버튼의 말을 바꾼다. 겹치지 않으면 화면도 누르는 횟수도 그대로다 ([#247](https://github.com/tlswltjq/spring-ade/issues/247)) | 맡길 때마다 확인하게 하면 읽지 않고 누른다 | `WorkOverlaps`, `OverlapRow` |
| 이슈의 목록은 저장하지 않고 열 때마다 GitHub에서 읽는다. 스스로 새로 고치지 않는다. 한 번에 1000개까지만 본다 ([#187](https://github.com/tlswltjq/spring-ade/issues/187)) | 맞춰 둘 것이 늘지 않는다. 5초마다 읽으면 호출 한도를 쓴다 | `HttpIssueList` |
| 멈춘 프로젝트를 다시 시작하는 버튼은 시작할 설정의 버전을 말한다. 새 설정으로 시작하는 버튼은 따로 있다 ([#240](https://github.com/tlswltjq/spring-ade/issues/240)) | `Resume`만으로는 저장해 둔 새 설정이 쓰이는지 알 수 없다. 그사이 설정이 바뀌었으면 `project.version`이 달라 거절된다 | `ProjectOverviewPage`, `ProjectActivator` |
| 설정의 화면은 자주 고치는 것만 펼친다. 나머지는 "고급 설정"에 접고, 기본값이 아닌 것은 접은 줄에 적는다 ([#240](https://github.com/tlswltjq/spring-ade/issues/240)) | 고를 것이 많으면 무엇을 정해야 하는지 보이지 않는다. 접은 것이 다르게 정해져 있으면 알아야 한다 | `ProjectSettingsPage` |
| 고치지 않은 범위와 지시는 넘기지 않는다 ([#122](https://github.com/tlswltjq/spring-ade/issues/122)) | 그대로 맡긴 수와 고친 수로 분석을 평가한다. browser가 줄바꿈을 바꿔 보내므로 그냥 비교하면 모두 고친 것이 된다 | `ProposalForm` |

### 이슈의 댓글

| 정한 것 | 이유 | 바꿀 곳 |
| --- | --- | --- |
| 댓글로는 이슈 전체만, 설정에 적은 에이전트에 맡긴다 ([#96](https://github.com/tlswltjq/spring-ade/issues/96)) | 범위와 에이전트까지 댓글로 적게 하면 문법이 생긴다 | `IssueRequestSubmitter` |
| `/ade #12 뒤에`로 시작하면 순서로 읽는다. 번호로 작업 하나를 정할 수 없으면 맡지 않는다 ([#173](https://github.com/tlswltjq/spring-ade/issues/173)) | 순서를 적었는데 조용히 바로 시작하면 충돌하고 token을 쓴다. 번호를 여럿 적었으면 하나라도 정할 수 없을 때 모두 맡지 않는다. 순서로 읽는 모양은 하나로 좁게 두고, 순서인지 지시인지 알 수 없는 말은 맡지 않고 다시 쓰게 한다(`PriorOrder.hasUnread`). 순서만 첫 줄에 적으면 다음 줄부터는 지시로 확정해, 다시 쓴 것을 또 묻지 않는다. 저장하는 것은 번호가 아니라 작업의 id다 | `Remark`, `TaskSequencer` |
| 열린 PR이나 끝나지 않은 일이 있는 이슈에 다시 시키면 맡지 않고 알린다. 첫 줄이 정확히 `/ade 별도 작업`이면 맡는다. 병합된 PR은 막지 않는다 ([#247](https://github.com/tlswltjq/spring-ade/issues/247)) | 대개 연 PR을 고치려고 쓴 것이라, 그대로 맡기면 PR이 둘이 된다 | `Remark`, `WorkOverlaps` |
| 멈춘 작업의 이슈에 다시 시키면, 그것을 기다리던 작업들이 새 작업을 기다리게 바꾼다 ([#173](https://github.com/tlswltjq/spring-ade/issues/173)) | 실패하면 새로 시키라고 답하는데, 그대로 하면 뒤의 작업은 옛 작업을 끝없이 기다린다. PR이 열려 있을 때 다시 시켰으면 그 PR이 닫힐 때 바꾼다 | `TaskSequencer`, `PullRequestTracker` |
| 질문의 답은 `/ade Q12`로 시작하거나, 물은 적이 있는 곳에 숫자(`2`, `2번`)만 적은 것이다. 답을 기다리는 이슈에 다른 말을 쓰면 새로 맡지 않고 답하는 법을 알린다 ([#212](https://github.com/tlswltjq/spring-ade/issues/212)) | 답하려고 쓴 숫자가 지시로 읽히면 token을 쓰고 엉뚱한 일을 한다. 물은 적이 없는 곳에서는 전처럼 지시다 | `InquiryRemark`, `IssueRequestSubmitter` |
| 바꿀 것이 없다고 끝난 작업은 근거로 든 파일이 있고 맞는 검증이 실패하지 않아야 뒤의 작업을 시작한다. 맞는 검증이 없으면 시작하되 확인하지 못했다고 적는다. 지어낸 근거가 섞였으면 코드를 실행한 검증이 통과해야 시작한다 ([#237](https://github.com/tlswltjq/spring-ade/issues/237)) | 검증이 없는 저장소에서 늘 사람을 기다리게 하면 이어서 맡기는 뜻이 없다. agent의 말뿐이면 틀린 앞의 일 위에 뒤의 일을 쌓는다 | `NoChangeExaminer`, `NoChangeResult`, `TaskSql.UNDECIDED` |
| 첫 줄이 정확히 `/ade 분석`일 때만 분석이다 ([#126](https://github.com/tlswltjq/spring-ade/issues/126)) | "분석 화면을 고친다"처럼 분석으로 시작하는 지시도 작업으로 맡길 수 있어야 한다 | `Remark` |
| 분석의 결과를 이슈에 모두 적는다. 고르는 것은 화면에서 한다 ([#126](https://github.com/tlswltjq/spring-ade/issues/126)) | 화면은 서버를 켠 컴퓨터에서만 열린다. 댓글로 고르게 하면 번호와 답을 적는 문법이 생긴다 | `PullRequestWriter`, `IssueReporter` |
| 서버가 저장소를 처음 본 때부터 쓴 댓글만 본다 ([#96](https://github.com/tlswltjq/spring-ade/issues/96)) | 쌓여 있던 댓글로 여러 작업이 한꺼번에 시작되지 않는다 | `issue_watch`. 프로젝트면 `project`의 `watch_from` |
| webhook을 받지 않고 1분마다 읽는다 | 서버가 밖에서 접속되지 않는다 | `WorkerScheduler` |

### 자원과 실행기

| 정한 것 | 이유 | 바꿀 곳 |
| --- | --- | --- |
| `ade.mode=app`이면 기본 에이전트가 없을 때 서버가 등록한다. 이미 있으면 고치지 않는다 ([#197](https://github.com/tlswltjq/spring-ade/issues/197)) | 처음 쓰는 사람이 모델과 상한을 정하지 않아도 첫 작업을 맡길 수 있다 | `DefaultAgentRegistrar`, `StarterAgents` |
| Codex를 넣었다 ([#42](https://github.com/tlswltjq/spring-ade/issues/42)) | 사용자가 3단계에서 뺐던 것을, 묻지 말고 이어서 개발하라는 말에 따라 Claude가 다시 시작했다. ChatGPT 구독으로 실행하는 것과 공개 저장소에도 쓰는 것은 사용자가 정했다([#391](https://github.com/tlswltjq/spring-ade/issues/391)) | `ResourceType`, `CodexCliAgentRunner` |
| ChatGPT 구독이 있으면 Codex는 구독만 쓴다. 한도에 걸려도 OpenAI API key로 넘어가지 않는다 ([#391](https://github.com/tlswltjq/spring-ade/issues/391)) | Claude Code와 같게 했다. 구독으로 하던 일에 시키지 않은 돈이 나가지 않는다 | `AgentExecutor`, `AgentResources` |
| ChatGPT 구독으로 실행할 때도 추정 비용으로 상한을 적용하고, 한도는 Codex가 알려 주는 사용률로 읽는다 ([#391](https://github.com/tlswltjq/spring-ade/issues/391)) | 구독의 한도를 한 작업이 다 쓰지 않게 한다. 사용률을 알아야 걸리기 전에 멈추고 초기화까지 기다린다 | `CodexCliAgentRunner`, `CodexSession.readQuotas` |
| 자원은 `type`마다 하나다. 구독은 한 번에 하나만 실행한다 ([#36](https://github.com/tlswltjq/spring-ade/issues/36), [#334](https://github.com/tlswltjq/spring-ade/issues/334)) | 구독의 한도는 한 사람이 쓰는 것을 전제로 한다. 바꾸기 전에 약관부터 본다 | `AgentResource.kt` |
| 코드를 고칠 도구가 없는 에이전트는 구현을 맡지 못한다. 용도를 적는 칸을 두지 않고 허용한 도구로 정한다. 모르는 도구가 있으면 막지 않는다 ([#247](https://github.com/tlswltjq/spring-ade/issues/247)) | 고를 것이 늘지 않고, 적은 용도와 실제 도구가 어긋나지 않는다. 잘못 막으면 맡긴 일이 멈춘다 | `AgentProfile.takes`, `AgentReader.findAllFor` |
| `fallback`은 한도뿐 아니라 자리가 없을 때도 넘어간다. 작업마다 원래 에이전트부터 다시 본다 ([#65](https://github.com/tlswltjq/spring-ade/issues/65)) | 기다리지 않으려고 적는 것이다 | `ResourceReserver` |
| 여러 구독의 한도를 나눠 쓰는 규칙(`selection`, `last-day`)을 없앴다. Claude Code는 구독이 있으면 구독만 쓰고, 한도에 걸려도 API key로 스스로 넘어가지 않는다 ([#334](https://github.com/tlswltjq/spring-ade/issues/334)) | 구독 관리는 ADE가 푸는 문제에서 뺐다. 자원이 하나면 고를 것이 없다. 시키지 않은 돈을 쓰지 않는다 | `AgentExecutor`, `AgentResources` |
| API key는 상한의 1.2배를 예약한다 ([#36](https://github.com/tlswltjq/spring-ade/issues/36)) | 상한은 넘긴 뒤에야 멈춘다 | `AgentResource.kt` |
| 한도의 초기화 시각을 모르면 한 시간 뒤에 다시 써 본다 | 걸린 구독으로 되풀이해 실행하지 않는다 | `ResourceState` |

### 복구와 분석, 지표

| 정한 것 | 이유 | 바꿀 곳 |
| --- | --- | --- |
| 연달아 3번 끊긴 작업은 `FAILED`로 끝낸다 ([#27](https://github.com/tlswltjq/spring-ade/issues/27)) | 그 작업이 서버를 멈추게 한 것일 수 있다 | `ade.worker.max-interruptions` |
| 끊긴 agent는 대화를 잇지 않고 처음부터 한다 ([#27](https://github.com/tlswltjq/spring-ade/issues/27)) | 끊긴 순간의 파일과 대화가 어긋날 수 있다 | `TaskClaimer`, `TaskPreparer` |
| 백업에서 되살린 뒤 어떻게 됐는지 알 수 없는 일은 다시 하지 않는다 ([#141](https://github.com/tlswltjq/spring-ade/issues/141)) | token을 두 번 쓰거나 취소한 일을 되살리지 않는다. 기다리던 작업이 많았으면 하나씩 다시 맡겨야 한다 | `RestorationSettler`, `RestoredTaskChecker` |
| DB 하나에 서버 하나다 ([#27](https://github.com/tlswltjq/spring-ade/issues/27)) | `RUNNING`으로 남은 것을 모두 끊긴 것으로 볼 수 있어 단순하다 | `InterruptedTaskRecoverer`. 바꾸는 비용이 크다 |
| 분석은 한 번에 하나, 끊기면 다시 하지 않는다. 모델 호출 40번, 도구 호출 150번까지다 ([#47](https://github.com/tlswltjq/spring-ade/issues/47)) | 몇 분이면 끝나고 기다리는 사람이 있다 | `ade.analysis`, `AnalysisFinisher` |
| 분석은 API의 사용 한도가 풀리기를 자리를 쥔 채 한 시간까지 기다린다 ([#287](https://github.com/tlswltjq/spring-ade/issues/287)) | 한 번에 하나씩 하고, 같은 key를 쓰는 작업을 먼저 시작해도 같은 한도에 걸린다. 다른 key를 쓰는 분석도 그동안 기다리는 것이 단점이다 | `IssueAnalyzer.MAX_WAIT` |
| 제안이 있으면 질문의 답은 지시에 붙이고, 답을 넣어 다시 분석하지 않는다. 한 번 답하면 바꿀 수 없다 ([#96](https://github.com/tlswltjq/spring-ade/issues/96)) | 다시 분석하면 비용이 두 배이고 제안이 통째로 바뀐다. 답이 바뀌면 이미 맡긴 작업과 어긋난다 | `ProposalDecider`, `QuestionAnswerer` |
| 제안 없이 질문만 낸 분석은 다음 일이 시작될 때까지 할 일이다. 화면에서 답하고 이어서 분석하거나 그만둔다 ([#243](https://github.com/tlswltjq/spring-ade/issues/243)) | 답만 적고 다시 분석하지 않으면 아무것도 이어지지 않는다 | `ProjectSql.UNDECIDED`, `AnalysisContinuer` |
| 제안은 한 번 정하면 바꿀 수 없다 ([#47](https://github.com/tlswltjq/spring-ade/issues/47)) | 고른 수와 버린 수로 분석을 평가한다 | `ProposalDecider` |
| `ade` 라벨로 맡긴 이슈가 아니면 PR을 병합해도 이슈는 닫히지 않는다 | 작업이 이슈의 일부만 했을 수 있다 | `PullRequestWriter` |
| 커밋 작성자는 GitHub App의 봇 계정이다. App이 없는 서버(`ade.mode=local`)는 `spring-ade`다 ([#352](https://github.com/tlswltjq/spring-ade/issues/352)) | ADE가 작성한 커밋을 GitHub에서 구분할 수 있다. 토큰 방식에는 연결할 봇 계정이 없다 | `AppCommitAuthors`, `AdeConfiguration` |
| 성능의 기준은 끝난 시도 20,000개와 기다리는 작업 1,000개에서 p95 100ms다 ([#62](https://github.com/tlswltjq/spring-ade/issues/62)) | 하루 50개씩 1년 남짓의 양이다. 기다리는 작업이 5,000개면 넘는다 | `TaskClaimer` |

## 아직 모르는 것

모두 가짜 agent, 가짜 모델 API, 가짜 GitHub로 확인했다. GitHub에서 읽는 것은 진짜 기록과도 맞춰 보았다([#179](https://github.com/tlswltjq/spring-ade/issues/179)). 실제 계정으로는 한 번도 돌리지 않았다([#7](https://github.com/tlswltjq/spring-ade/issues/7)). 처음 돌릴 때 틀릴 수 있는 것은 이렇다.

- PR을 열고, 댓글을 달고, push할 때와 호출 한도를 넘었을 때 GitHub가 실제로 어떻게 답하는지
- Actions의 로그를 내려받는 주소(302)를 서버가 그대로 따라갈 수 있는지(`HttpCiRuns`). GitHub의 문서대로 만들었다
- 구독의 사용률과 초기화 시각이 실제로 어떤 모양으로 오는지(`ClaudeOutput`)
- `ade.model-prices`로 계산한 Codex와 분석의 비용이 실제 청구와 맞는지
- ChatGPT 구독으로 Codex를 실행할 때 실제 서버가 어떻게 답하는지. 가짜 로그인과 가짜 API로만 확인했다. 모델을 부르는 주소(`docker/agent/codex/config.toml`의 `chatgpt`)가 받아들여지는지, 접근 token이 얼마 만에 만료되는지, 한도와 로그인 거절이 어떤 모양으로 오는지를 실제 계정으로 처음 실행할 때 본다
- Windows와 macOS의 Docker Desktop에서 network 격리가 Linux와 같은지. 켜기 전에 `./gradlew preflight`로 확인한다

## 설치 서버의 보안 진단

설치 서버의 CLI는 GitHub에서 저장소 정보를 읽고 ADE 프로젝트 설정을 별도로 대조합니다. 설치 폴더에 예전 Compose DB가 남은 상태에서 서버가 외부 MySQL로 옮겨가도 과거 값을 운영 설정으로 표시하지 않도록 합니다.

- systemd가 서비스 실행마다 전용 디렉터리 `/run/ade-audit`를 만듭니다. 앱 모드 서버가 준비되면 실제 JDBC 연결의 기본 데이터베이스 이름이 `ade`인지 확인하고 현재 서비스 실행 ID와 MySQL 서버 UUID만 기록합니다. 진단 기록을 만들 수 없어도 서버는 계속 실행합니다.
- CLI는 설정 조회 전후에 실행 ID와 기록을 대조합니다. Compose DB에서 설정을 조회하는 SQL은 MySQL 서버 UUID가 일치하는 행만 반환합니다. 저장소 이름이 재사용된 경우를 위해 GitHub의 숫자 ID도 비교합니다.
- 이 검사는 MySQL 서버 UUID가 인스턴스별로 고유하다는 전제를 사용합니다. 외부 DB에 직접 접속하지 않으며 JDBC 주소나 인증 정보를 진단 파일에 저장하지 않습니다.
