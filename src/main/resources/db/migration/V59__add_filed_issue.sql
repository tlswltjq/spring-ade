-- ADE가 GitHub에 등록하는 이슈(ade.mode=app). 사람이 화면에서 적었거나, 에이전트가 작업과 리뷰 중에 발견한 것이다. 목표를 나눈 이슈는 goal_issue에 있다.
create table filed_issue (
    -- 앱이 만든 값("fil_" + 16진수 32자). 이슈의 본문에 보이지 않게 적어, 이미 만들었는지 찾는다. 미리 알 수 없어야 한다.
    id                  varchar(36)   not null,
    project_id          varchar(36)   not null,
    -- 어디에서 등록했는지. SCREEN(사람이 화면에서), WORK(에이전트가 작업 중에)
    origin              varchar(20)   not null,
    -- 사람이 등록한 이슈에서 몇 단계 떨어졌는지. 화면에서 등록했으면 0, 사람이 쓴 이슈의 작업에서 발견했으면 1, ADE가 만든 이슈의 작업에서 발견했으면 2 이상이다.
    depth               int           not null,
    title               varchar(200)  not null,
    -- 제목을 비교할 때 쓰는 값(IssueDraft.keyOf).
    title_key           varchar(200)  not null,
    -- 에이전트에는 GitHub의 본문이 아니라 이것을 넘긴다. 저장소의 다른 구성원이 고쳤을 수 있다.
    body                mediumtext    not null,
    -- 근거로 든 "경로:줄 설명". 문자열의 목록이다. 화면에서 등록했으면 비어 있다.
    evidence            json          not null,
    -- 등록한 사람과 그때의 GitHub 이름. SCREEN이면 있다.
    created_by          varchar(36),
    created_login       varchar(100),
    -- 발견한 작업과 시도, 그 작업의 이슈(외부 PR의 리뷰면 PR) 번호. WORK면 있다. 외래 키를 두지 않는 것은 goal_round의 task_id와 같은 까닭이다.
    task_id             varchar(36),
    attempt_id          varchar(36),
    source_number       int,
    -- 아래 셋은 goal의 것과 뜻이 같다.
    issue_number        int,
    issue_requested_at  datetime(6),
    issue_refusals      int           not null default 0,
    --   PENDING(아직 등록하지 않았다), FILED(등록했다), DUPLICATE(같은 이슈가 있어 등록하지 않았다), REFUSED(GitHub가 여러 번 거절해 그만뒀다)
    status              varchar(20)   not null,
    -- DUPLICATE면 이미 있던 이슈의 번호.
    duplicate_of        int,
    -- 마지막으로 등록하지 못한 이유. 등록했으면 없다. DUPLICATE면 등록을 기다리다 뒤늦게 안 것에만 있다.
    reason              varchar(500),
    created_at          datetime(6)   not null,
    -- PENDING이 아니게 된 때.
    settled_at          datetime(6),
    constraint pk_filed_issue primary key (id),
    constraint fk_filed_issue_project foreign key (project_id) references project (id),
    constraint fk_filed_issue_user foreign key (created_by) references ade_user (id),
    constraint ck_filed_issue_origin check ((origin = 'SCREEN' and created_by is not null and created_login is not null and task_id is null and attempt_id is null and source_number is null)
        or (origin = 'WORK' and created_by is null and created_login is null and task_id is not null and attempt_id is not null and source_number is not null)),
    constraint ck_filed_issue_status check ((status = 'PENDING' and settled_at is null and issue_number is null and duplicate_of is null)
        or (status = 'FILED' and settled_at is not null and issue_number is not null and duplicate_of is null)
        or (status = 'DUPLICATE' and settled_at is not null and issue_number is null and duplicate_of is not null)
        or (status = 'REFUSED' and settled_at is not null and issue_number is null and duplicate_of is null)),
    -- 이슈 하나는 한 번만 등록한 것이다.
    constraint uq_filed_issue_number unique (project_id, issue_number),
    key ix_filed_issue_title (project_id, title_key),
    key ix_filed_issue_status (status, created_at),
    key ix_filed_issue_task (task_id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
