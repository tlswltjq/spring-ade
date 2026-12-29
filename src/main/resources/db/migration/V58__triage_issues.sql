-- 프로젝트의 이슈를 어디까지 자동으로 처리할지. 저장한 적이 없으면 OFF다.
create table project_issue_flow (
    project_id varchar(36) not null,
    --   OFF(사용 안 함), TRIAGE(분류만), AUTO(작은 이슈는 바로 작업)
    mode       varchar(20) not null,
    -- 이때부터 등록한 이슈만 분류한다. OFF면 null이다. GitHub의 시각이다.
    since      datetime(6),
    updated_at datetime(6) not null,
    constraint pk_project_issue_flow primary key (project_id),
    constraint fk_project_issue_flow_project foreign key (project_id) references project (id),
    constraint ck_project_issue_flow_mode check (mode in ('OFF', 'TRIAGE', 'AUTO')),
    constraint ck_project_issue_flow_since check ((mode = 'OFF') = (since is null))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 이슈의 분류. 이슈마다 한 행이고, 기다리는 순서도 이 table로 정한다.
create table issue_triage (
    -- 앱이 만든 값("tri_" + 16진수 32자).
    id                 varchar(36)  not null,
    project_id         varchar(36)  not null,
    -- GitHub의 "owner/name".
    repo               varchar(200) not null,
    issue_number       int          not null,
    -- 이슈를 등록한 사람의 GitHub 이름.
    author             varchar(100) not null,
    -- 저장소에 권한이 있는 사람이나 ADE가 등록했다. 외부인의 이슈가 많아도 먼저 분류한다.
    trusted            boolean      not null,
    --   WAITING -> RUNNING -> DONE, FAILED, CLOSED(분류하기 전에 닫힘), SKIPPED(기다리는 사이에 설정을 끔). 나중에 다시 할 수 있으면 RUNNING -> WAITING
    status             varchar(20)  not null,
    -- 모델을 호출한 횟수. 사용 한도나 장애로 하지 못한 것은 세지 않는다.
    attempts           int          not null default 0,
    next_attempt_at    datetime(6),

    -- DONE에만 있다.
    kind               varchar(20),
    grade              varchar(2),
    decision           varchar(20),
    reason             varchar(1000),
    duplicate_of       int,
    -- 마지막으로 분류하지 못한 이유.
    failure_reason     varchar(1000),
    -- GitHub에 라벨을 붙인 때.
    labeled_at         datetime(6),

    -- 마지막 실행.
    model              varchar(100),
    resource_name      varchar(100),
    reserved_usd       decimal(12, 6),
    -- 추정 비용과 예산에서 뺀 금액. 여러 번 실행했으면 모두 더한 것이다.
    estimated_cost_usd decimal(12, 6),
    charged_usd        decimal(12, 6),
    created_at         datetime(6)  not null,
    started_at         datetime(6),
    finished_at        datetime(6),
    constraint pk_issue_triage primary key (id),
    constraint uq_issue_triage_issue unique (project_id, issue_number),
    constraint fk_issue_triage_project foreign key (project_id) references project (id),
    constraint ck_issue_triage_status check (status in ('WAITING', 'RUNNING', 'DONE', 'FAILED', 'CLOSED', 'SKIPPED')),
    constraint ck_issue_triage_kind check (kind in ('BUG', 'ENHANCEMENT', 'DOCUMENTATION', 'QUESTION')),
    constraint ck_issue_triage_grade check (grade in ('T1', 'T2', 'T3', 'T4')),
    constraint ck_issue_triage_decision check (decision in ('WORK', 'DUPLICATE', 'ALREADY_DONE', 'OUT_OF_SCOPE', 'QUESTION', 'NEEDS_INFO', 'NEEDS_DECISION')),
    constraint ck_issue_triage_result check (status <> 'DONE' or (kind is not null and grade is not null and decision is not null and reason is not null)),
    key ix_issue_triage_queue (status, trusted, created_at),
    key ix_issue_triage_started (project_id, started_at),
    key ix_issue_triage_resource (resource_name, status),
    key ix_issue_triage_charged (resource_name, charged_usd)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
