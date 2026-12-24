-- 분석. 이슈 하나를 모델이 읽고 작업으로 나눈 한 번의 실행이 한 행이다. queue도 이 table이다.
-- 끊기거나 실패한 분석은 다시 실행하지 않는다. 다시 하려면 새로 접수한다.
create table analysis (
    -- 앱이 만든 값("ana_" + 16진수 32자).
    id                 varchar(36)   not null,
    -- GitHub의 "owner/name".
    repo               varchar(200)  not null,
    issue_number       int           not null,
    agent_name         varchar(50)   not null,
    --   QUEUED -> RUNNING -> SUCCEEDED, FAILED, INTERRUPTED(서버 중단). 실행할 수 없으면 QUEUED -> FAILED
    status             varchar(20)   not null,
    created_at         datetime(6)   not null,

    -- 시작할 때 정한 것. QUEUED면 없다.
    agent_version      int,
    model              varchar(100),
    resource_name      varchar(100),
    -- 그 자원을 고른 이유.
    resource_reason    varchar(1000),
    reserved_usd       decimal(12, 6),
    started_at         datetime(6),

    -- 끝난 뒤에 적는 것.
    -- 읽은 commit. 저장소를 받기 전에 실패했으면 없다.
    commit_id          varchar(64),
    -- 이슈를 어떻게 이해했고 왜 이렇게 나눴는지. SUCCEEDED일 때만 있다.
    summary            varchar(2000),
    failure_reason     varchar(1000),
    model_calls        int,
    tool_calls         int,
    -- 쓴 token을 끝까지 셌으면 1, 답을 받지 못한 호출이 있으면 0이다. 모델을 부르지 않았거나 서버가 멈췄으면 아래까지 null이다.
    usage_complete     boolean,
    input_tokens       bigint,
    output_tokens      bigint,
    cache_read_tokens  bigint,
    cache_write_tokens bigint,
    -- 설정의 가격표로 계산한 추정이다.
    estimated_cost_usd decimal(12, 6),
    -- 예산에서 뺀 금액. 쓴 양을 모르면 예약한 금액이다.
    charged_usd        decimal(12, 6),
    finished_at        datetime(6),

    -- 진행 중이면 1, 끝났으면 null이다. 아래 유일 제약에만 쓴다.
    active             tinyint generated always as (if(status in ('QUEUED', 'RUNNING'), 1, null)) virtual,
    constraint pk_analysis primary key (id),
    -- 같은 이슈에 진행 중인 분석은 하나다. null은 서로 겹치지 않아 끝난 분석은 여럿일 수 있다.
    constraint uq_analysis_active unique (repo, issue_number, active),
    constraint fk_analysis_agent foreign key (agent_name) references agent (name),
    constraint fk_analysis_agent_version foreign key (agent_name, agent_version) references agent_version (agent_name, version),
    constraint ck_analysis_status check (status in ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'INTERRUPTED')),
    constraint ck_analysis_issue_number check (issue_number > 0),
    key ix_analysis_queue (status, created_at, id),
    key ix_analysis_resource (resource_name, status)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 분석이 낸 제안. 작업 하나로 맡기자는 것이 한 행이다. 분석의 끝과 한 트랜잭션에 저장한다.
create table analysis_proposal (
    analysis_id     varchar(36)   not null,
    -- 1부터 센다. 먼저 해야 하는 것부터다.
    proposal_number int           not null,
    -- 이슈 전체를 작업 하나로 맡기자는 것이면 null이다.
    scope           varchar(50),
    instruction     varchar(4000) not null,
    reason          varchar(2000) not null,
    -- 근거로 읽은 파일의 경로. 문자열의 목록이다.
    evidence_files  json          not null,
    constraint pk_analysis_proposal primary key (analysis_id, proposal_number),
    constraint fk_analysis_proposal_analysis foreign key (analysis_id) references analysis (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
