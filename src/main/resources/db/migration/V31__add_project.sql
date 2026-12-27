-- 저장소를 설정 파일이 아니라 DB의 프로젝트로 등록한다(ade.mode=app). local에서는 새 table을 쓰지 않고, 있던 table에 더한 column은 null이다.

-- 로그인한 사람. token은 저장하지 않는다.
create table ade_user (
    -- 앱이 만든 값("usr_" + 16진수 32자).
    id             varchar(36)  not null,
    -- GitHub의 숫자 id. 이름은 바뀌고 남이 다시 쓸 수 있다.
    github_user_id bigint       not null,
    login          varchar(100) not null,
    created_at     datetime(6)  not null,
    constraint pk_ade_user primary key (id),
    constraint uq_ade_user_github unique (github_user_id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 프로젝트를 모아 두는 자리. 지금은 사람마다 하나다.
create table workspace (
    id         varchar(36)  not null,
    name       varchar(100) not null,
    created_at datetime(6)  not null,
    constraint pk_workspace primary key (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

create table workspace_member (
    workspace_id varchar(36) not null,
    user_id      varchar(36) not null,
    role         varchar(20) not null,
    constraint pk_workspace_member primary key (workspace_id, user_id),
    constraint fk_workspace_member_workspace foreign key (workspace_id) references workspace (id),
    constraint fk_workspace_member_user foreign key (user_id) references ade_user (id),
    constraint ck_workspace_member_role check (role = 'OWNER')
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- GitHub App을 설치한 계정.
create table github_installation (
    -- GitHub의 숫자 id.
    id            bigint       not null,
    -- 설치한 사람이 로그인해 연결하기 전이면 null이다. 다른 workspace로 저절로 옮기지 않는다.
    workspace_id  varchar(36),
    account_id    bigint       not null,
    account_login varchar(100) not null,
    status        varchar(20)  not null,
    -- 받은 권한. 예: {"contents": "write"}
    permissions   json         not null,
    -- GitHub에서 마지막으로 읽은 때.
    synced_at     datetime(6)  not null,
    constraint pk_github_installation primary key (id),
    constraint fk_github_installation_workspace foreign key (workspace_id) references workspace (id),
    constraint ck_github_installation_status check (status in ('ACTIVE', 'SUSPENDED', 'REMOVED'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 설치가 볼 수 있는 저장소를 적어 둔 것. 이것만 보고 실행하지 않는다.
create table github_repository (
    -- GitHub의 숫자 id. 이름이 바뀌어도 같다.
    id              bigint       not null,
    installation_id bigint       not null,
    -- 지금의 "owner/name". 이름이 바뀌는 사이에는 두 행이 같을 수 있어 유일하게 두지 않는다.
    full_name       varchar(200) not null,
    default_branch  varchar(200) not null,
    is_private      boolean      not null,
    -- 지금 설치에서 볼 수 있는지.
    has_access      boolean      not null,
    synced_at       datetime(6)  not null,
    constraint pk_github_repository primary key (id),
    constraint fk_github_repository_installation foreign key (installation_id) references github_installation (id),
    key ix_github_repository_name (full_name)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 등록한 저장소. 보관한 뒤 다시 등록하면 같은 행을 되살린다.
create table project (
    -- 앱이 만든 값("prj_" + 16진수 32자).
    id                 varchar(36) not null,
    workspace_id       varchar(36) not null,
    repository_id      bigint      not null,
    state              varchar(20) not null,
    -- 새 일이 따를 설정. 활성화하기 전이면 null이다.
    active_revision_id varchar(36),
    -- 이때부터 쓴 댓글에만 움직인다. GitHub의 시각이다. 활성화하거나 다시 시작할 때 바꾼다.
    watch_from         datetime(6),
    -- 이슈의 댓글을 읽은 곳. 읽은 댓글이 마지막으로 바뀐 때다.
    read_until         datetime(6),
    -- 상태나 설정이 바뀔 때마다 하나씩 는다. 화면을 연 뒤에 바뀌었는지 본다.
    version            int         not null,
    blocked_reason     varchar(500),
    created_at         datetime(6) not null,
    constraint pk_project primary key (id),
    constraint uq_project_repository unique (repository_id),
    constraint fk_project_workspace foreign key (workspace_id) references workspace (id),
    constraint fk_project_repository foreign key (repository_id) references github_repository (id),
    constraint ck_project_state check (state in ('DRAFT', 'VERIFYING', 'READY', 'PAUSED', 'BLOCKED', 'ARCHIVED'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 프로젝트의 설정. 저장한 뒤에는 바꾸지 않는다. 고치면 새 행이다. 접수한 일은 그때의 설정을 끝까지 따른다.
create table project_revision (
    id            varchar(36)  not null,
    project_id    varchar(36)  not null,
    -- 프로젝트마다 1부터 센다.
    revision      int          not null,
    base_branch   varchar(200) not null,
    -- 적지 않았으면 null이고, 서버의 기본 에이전트가 맡는다.
    agent         varchar(50),
    analyst       varchar(50),
    -- 사람이 고른 준비 방법의 이름(ade.setup-profiles). 아래 셋은 저장할 때의 그 내용이다.
    setup_profile varchar(50),
    image         varchar(300) not null,
    setup         text,
    -- 연결할 수 있는 주소. 문자열의 목록이다. 정하지 않았으면 null이다.
    allowed_hosts json,
    -- [{"paths": [], "command": "", "timeLimitSeconds": 1, "dependsOn": []}]
    checks        json         not null,
    -- 저장한 사람. 설정 파일에서 옮겼으면 null이다.
    created_by    varchar(36),
    created_at    datetime(6)  not null,
    constraint pk_project_revision primary key (id),
    constraint uq_project_revision unique (project_id, revision),
    constraint fk_project_revision_project foreign key (project_id) references project (id),
    constraint fk_project_revision_user foreign key (created_by) references ade_user (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
alter table project
    add constraint fk_project_active_revision foreign key (active_revision_id) references project_revision (id);

-- 설정대로 검증이 도는지 격리한 container에서 확인한 것.
create table project_verification (
    id           varchar(36) not null,
    revision_id  varchar(36) not null,
    --   QUEUED -> RUNNING -> SUCCEEDED, FAILED, CANCELED, INTERRUPTED(서버 중단)
    status       varchar(20) not null,
    -- 확인한 commit과 image. 시작하기 전이면 null이다.
    base_commit  varchar(64),
    image_digest varchar(200),
    -- 통과하지 못한 이유와 출력의 끝.
    reason       text,
    created_at   datetime(6) not null,
    started_at   datetime(6),
    ended_at     datetime(6),
    active       tinyint generated always as (if(status in ('QUEUED', 'RUNNING'), 1, null)) virtual,
    constraint pk_project_verification primary key (id),
    constraint uq_project_verification_active unique (revision_id, active),
    constraint fk_project_verification_revision foreign key (revision_id) references project_revision (id),
    constraint ck_project_verification_status check (status in ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'CANCELED', 'INTERRUPTED')),
    key ix_project_verification_queue (status, created_at)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- GitHub가 보낸 webhook. 내용은 저장하지 않는다. 무엇이 왔는지만 적고 지금의 상태를 GitHub에서 다시 읽는다.
create table github_delivery (
    -- GitHub가 붙인 id. 다시 보내도 같다.
    id              varchar(100) not null,
    event           varchar(50)  not null,
    action          varchar(50),
    installation_id bigint,
    status          varchar(20)  not null,
    attempts        int          not null,
    next_try_at     datetime(6),
    received_at     datetime(6)  not null,
    handled_at      datetime(6),
    constraint pk_github_delivery primary key (id),
    constraint ck_github_delivery_status check (status in ('RECEIVED', 'HANDLED', 'IGNORED', 'FAILED')),
    key ix_github_delivery_pending (status, next_try_at)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 누가 무엇을 바꿨는지. 고치지 않고 더하기만 한다.
create table project_audit (
    id         bigint       not null auto_increment,
    -- 사람이 한 것이 아니면 null이다. 예: 설치가 지워져 서버가 막았다.
    user_id    varchar(36),
    -- 프로젝트가 아닌 것(설치 연결 등)이면 null이다.
    project_id varchar(36),
    action     varchar(50)  not null,
    -- 무엇에, 어떻게. token은 적지 않는다.
    detail     varchar(500) not null,
    created_at datetime(6)  not null,
    constraint pk_project_audit primary key (id),
    constraint fk_project_audit_user foreign key (user_id) references ade_user (id),
    constraint fk_project_audit_project foreign key (project_id) references project (id),
    key ix_project_audit_project (project_id, id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 같은 요청을 두 번 받아도 한 번만 접수하게 하는 key. 접수와 한 트랜잭션에서 적는다.
create table submission_key (
    project_id   varchar(36)  not null,
    -- TASK, ANALYSIS
    action       varchar(20)  not null,
    request_key  varchar(100) not null,
    -- 본문의 SHA-256. 같은 key에 다른 본문이면 거절한다.
    payload_hash char(64)     not null,
    result_id    varchar(36)  not null,
    created_at   datetime(6)  not null,
    constraint pk_submission_key primary key (project_id, action, request_key),
    constraint fk_submission_key_project foreign key (project_id) references project (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 진행 중인 일은 프로젝트마다 하나다. 이름은 바뀌거나 다른 저장소가 다시 쓸 수 있어, 프로젝트가 있으면 이름 대신 그 id로 본다.
alter table task
    add column project_id varchar(36) after repo,
    add column revision_id varchar(36) after project_id,
    add column repo_key varchar(200) generated always as (ifnull(project_id, repo)) virtual,
    drop index uq_task_active,
    add constraint uq_task_active unique (repo_key, issue_number, scope, active),
    add constraint fk_task_project foreign key (project_id) references project (id),
    add constraint fk_task_revision foreign key (revision_id) references project_revision (id),
    add key ix_task_project (project_id, status, created_at),
    add key ix_task_project_issue (project_id, issue_number);
alter table analysis
    add column project_id varchar(36) after repo,
    add column revision_id varchar(36) after project_id,
    add column repo_key varchar(200) generated always as (ifnull(project_id, repo)) virtual,
    drop index uq_analysis_active,
    add constraint uq_analysis_active unique (repo_key, issue_number, active),
    add constraint fk_analysis_project foreign key (project_id) references project (id),
    add constraint fk_analysis_revision foreign key (revision_id) references project_revision (id),
    add key ix_analysis_project (project_id, status, created_at),
    add key ix_analysis_project_issue (project_id, issue_number);
-- 이슈의 댓글로 단 답. 작업이 되지 못한 요청에도 답하므로 프로젝트를 따로 적는다.
alter table reply
    add column project_id varchar(36) after repo,
    add constraint fk_reply_project foreign key (project_id) references project (id);
