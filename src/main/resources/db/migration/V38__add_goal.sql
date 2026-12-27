-- 지시 하나(Goal)를 이슈로 나누고, 차례로 맡기고, 끝날 때까지 되풀이한다(ade.mode=app).

create table goal (
    -- 앱이 만든 값("gol_" + 16진수 32자).
    id                 varchar(36)    not null,
    project_id         varchar(36)    not null,
    instruction        varchar(4000)  not null,
    -- 시작할 때의 기준 branch. 도중에 프로젝트의 것이 바뀌면 사람에게 묻는다.
    base_branch        varchar(200)   not null,
    --   ACTIVE(하고 있다), ASKING(사람의 답을 기다린다. 이미 맡긴 작업은 계속한다), LIMITED(상한에 닿아 새로 실행하지 않고 답을 기다린다),
    --   DONE(끝났다), STOPPED(사람이 멈췄다)
    status             varchar(20)    not null,
    -- 지금 몇 바퀴째인지. 1부터 센다. 첫 바퀴를 시작하기 전이면 0이다.
    round              int            not null,
    round_limit        int            not null,
    issue_limit        int            not null,
    -- 추정 비용의 상한.
    budget_usd         decimal(12, 6) not null,
    -- 첫 바퀴에서 지시를 풀어 적은 요구 사항. 문자열의 목록이다. 끝났는지는 이것을 하나씩 보고 정한다. 아직 없으면 null이다.
    requirements       json,
    -- 이 Goal의 GitHub 이슈. 아직 만들지 않았으면 null이다.
    issue_number       int,
    -- GitHub에 이슈를 만들라고 하기 바로 앞에 적는다. 번호가 없는데 이것이 있으면 만들어졌는지 모르는 것이다.
    issue_requested_at datetime(6),
    -- GitHub가 만들기를 거절한 횟수.
    issue_refusals     int            not null default 0,
    -- 이슈를 닫은 때.
    issue_closed_at    datetime(6),
    -- 지금 왜 나아가지 못하는지. 사람이 읽는다.
    note               varchar(500),
    created_by         varchar(36)    not null,
    created_at         datetime(6)    not null,
    updated_at         datetime(6)    not null,
    ended_at           datetime(6),
    constraint pk_goal primary key (id),
    constraint fk_goal_project foreign key (project_id) references project (id),
    constraint fk_goal_user foreign key (created_by) references ade_user (id),
    constraint ck_goal_status check (status in ('ACTIVE', 'ASKING', 'LIMITED', 'DONE', 'STOPPED')),
    constraint ck_goal_ended check ((status in ('DONE', 'STOPPED')) = (ended_at is not null)),
    key ix_goal_status (status),
    key ix_goal_project (project_id, created_at),
    key ix_goal_issue (project_id, issue_number)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 한 바퀴. 코드를 보고 무엇이 남았는지 정하는 작업(kind PLAN)이 앞에 있고, 거기서 나온 이슈를 모두 끝내면 다음 바퀴다.
create table goal_round (
    goal_id     varchar(36) not null,
    round       int         not null,
    -- 외래 키를 두지 않는다. task의 goal_id와 같은 까닭이다.
    task_id     varchar(36) not null,
    -- 나눈 결과.
    --   ISSUES(이슈로 나눴다), DONE(끝났다고 보았다), QUESTION(사람에게 물었다). 아직 끝나지 않았거나 실패했으면 null이다.
    outcome     varchar(20),
    -- 이 작업을 서버가 다시 시킨 횟수. goal_issue의 것과 뜻이 같다.
    retries     int         not null default 0,
    summary     text,
    -- 요구 사항마다 충족했는지와 근거. 첫 바퀴에는 없을 수 있다.
    findings    json,
    -- 본 commit.
    base_commit varchar(64),
    created_at  datetime(6) not null,
    planned_at  datetime(6),
    -- 이 바퀴의 일이 모두 멈춘 때.
    closed_at   datetime(6),
    constraint pk_goal_round primary key (goal_id, round),
    constraint uq_goal_round_task unique (task_id),
    constraint fk_goal_round_goal foreign key (goal_id) references goal (id),
    constraint ck_goal_round_outcome check (outcome in ('ISSUES', 'DONE', 'QUESTION'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- Goal을 나눈 이슈.
create table goal_issue (
    -- 앱이 만든 값("gis_" + 16진수 32자). 이슈의 본문에 보이지 않게 적어, 이미 만들었는지 찾는다. 미리 알 수 없어야 한다.
    id                 varchar(36)  not null,
    goal_id            varchar(36)  not null,
    -- Goal마다 1부터 센다.
    number             int          not null,
    round              int          not null,
    title              varchar(200) not null,
    -- 서버가 쓴 본문. agent에는 GitHub의 것이 아니라 이것을 넘긴다. 저장소의 다른 구성원이 고쳤을 수 있다.
    body               mediumtext   not null,
    -- 먼저 끝나야 할 이슈의 number. 없으면 null이다.
    after_number       int,
    -- 아래 셋은 goal의 것과 뜻이 같다.
    issue_number       int,
    issue_requested_at datetime(6),
    issue_refusals     int          not null default 0,
    issue_closed_at    datetime(6),
    -- 서버가 맡긴 작업. 사람이 이 이슈를 다시 맡기면 새 작업이 생길 수 있어, 지금의 작업은 이슈의 번호로 찾는다.
    task_id            varchar(36),
    -- 이 작업을 서버가 다시 시킨 횟수. 작업의 문제가 아닌 실패에만 다시 한다.
    retries            int          not null default 0,
    --   OPEN(하고 있다), DONE(병합했거나 바꿀 것이 없었다), DROPPED(하지 못한 채 바퀴가 끝났다. 다음 바퀴가 다시 정한다)
    status             varchar(20)  not null,
    -- DROPPED인 까닭. 다음 바퀴에 알려 준다.
    reason             varchar(1000),
    created_at         datetime(6)  not null,
    constraint pk_goal_issue primary key (id),
    constraint uq_goal_issue_number unique (goal_id, number),
    constraint fk_goal_issue_goal foreign key (goal_id) references goal (id),
    constraint ck_goal_issue_status check (status in ('OPEN', 'DONE', 'DROPPED')),
    key ix_goal_issue_issue (issue_number)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

alter table task
    --   CHANGE(코드를 고쳐 PR을 연다), PLAN(코드를 읽고 Goal을 나눈다. 고치지 않는다)
    add column kind varchar(20) not null default 'CHANGE' after id,
    -- 이 작업이 속한 Goal. 외래 키를 두지 않는다. 두면 작업을 넣을 때마다 Goal의 행을 잠근다.
    add column goal_id varchar(36) after revision_id,
    -- FAILED일 때의 종류(FailureCause). 이 column을 더하기 전에 실패한 것에는 없다.
    add column failure_cause varchar(30) after failure_reason,
    add constraint ck_task_kind check (kind in ('CHANGE', 'PLAN')),
    add key ix_task_goal (goal_id);

-- 이 시도가 쓸 수 있던 금액. 얼마를 썼는지 모르면 이만큼 쓴 것으로 본다. 구독에도 적는다. agent가 시작하지 않았으면 0이다.
alter table task_attempt add column limit_usd decimal(12, 6) after charged_usd;

-- Goal을 시작하며 서버가 켠 규칙이면 true다. Goal의 PR만 병합한다. 사람이 저장하면 false가 된다.
alter table project_auto_merge add column goal_only boolean not null default false after enabled;

-- Goal의 PR이 기준 branch와 충돌하면 서버가 풀기를 시작한다.
alter table task_fix
    drop constraint ck_task_fix_kind,
    add constraint ck_task_fix_kind check (
        (kind = 'CI' and failed_jobs is not null and failure_log is not null and request_url is null and reviewer is null) or
        (kind = 'REVIEW' and failed_jobs is null and request_url is not null and request_author is not null and request_remarks is not null and request_text is not null and reviewer is null) or
        (kind = 'MERGE_REVIEW' and failed_jobs is null and request_url is null and reviewer is not null) or
        (kind = 'CONFLICT' and failed_jobs is null and request_url is null and reviewer is null)
    );
