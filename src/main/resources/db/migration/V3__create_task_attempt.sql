-- 실행 시도. 작업을 위해 agent를 한 번 실행한 것이 한 행이다. 작업 하나에 여럿일 수 있다.
-- 문자열은 byte 그대로 비교한다(utf8mb4_0900_bin). 시각은 모두 UTC다.
create table task_attempt (
    -- 앱이 만든 값("att_" + 16진수 32자).
    id             varchar(36)   not null,
    task_id        varchar(36)   not null,
    -- 그 작업의 몇 번째 시도인지. 1부터 센다.
    attempt_number int           not null,
    --   RUNNING -> SUCCEEDED, FAILED, TIMED_OUT, INTERRUPTED(서버 중단)
    status         varchar(20)   not null,
    -- 무엇으로 실행했는지. 시작할 때의 설정값이다. 이후 설정이 바뀌어도 그대로 둔다.
    agent_name     varchar(100)  not null,
    executor       varchar(30)   not null,
    model          varchar(100)  not null,
    resource_name  varchar(100)  not null,
    billing        varchar(20)   not null,
    -- 실행한 Docker image와 CLI의 버전. 실행해 봐야 알 수 있어 비어 있을 수 있다.
    image          varchar(300),
    cli_version    varchar(50),
    session_id     varchar(100),
    started_at     datetime(6)   not null,
    -- 끝난 시각. RUNNING이면 없다.
    finished_at    datetime(6),
    -- 성공하지 못한 이유. SUCCEEDED면 없다.
    failure_reason varchar(1000),
    -- agent의 마지막 응답. PR 본문에 쓴다.
    final_response mediumtext,
    -- 실행 중이면 1, 끝났으면 null이다. status에서 DB가 계산한다. 아래 유일 제약에만 쓴다.
    active         tinyint generated always as (if(status = 'RUNNING', 1, null)) virtual,
    constraint pk_task_attempt primary key (id),
    constraint uq_task_attempt_number unique (task_id, attempt_number),
    -- 한 작업에서 동시에 도는 시도는 하나다. null은 서로 겹치지 않아 끝난 시도는 여럿일 수 있다.
    constraint uq_task_attempt_active unique (task_id, active),
    constraint fk_task_attempt_task foreign key (task_id) references task (id),
    constraint ck_task_attempt_status check (status in ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'INTERRUPTED'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- worker가 가장 오래 기다린 작업 하나를 찾아 잠근다. index가 없으면 기다리는 작업을 모두 읽고 잠가,
-- 동시에 꺼내는 다른 worker가 남은 작업을 보지 못한다.
create index ix_task_queue on task (status, created_at, id);
