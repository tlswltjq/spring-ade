-- 작업을 맡기는 에이전트. 이름을 등록할 때 이 행을 잠가, 같은 이름의 버전이 한 번에 하나씩 늘어나게 한다.
create table agent (
    name       varchar(50) not null,
    created_at datetime(6) not null,
    constraint pk_agent primary key (name)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 에이전트의 내용. 고치면 새 버전이 되고 앞의 버전은 바꾸지 않는다.
create table agent_version (
    agent_name         varchar(50)    not null,
    -- 1부터 센다.
    version            int            not null,
    executor           varchar(30)    not null,
    model              varchar(100)   not null,
    -- 맡기는 역할. 없으면 null이다.
    role               varchar(4000),
    -- 문자열의 목록.
    allowed_tools      json           not null,
    --   FIXED(하나만), ORDERED(적은 차례대로), AUTOMATIC(배분 규칙)
    selection          varchar(20)    not null,
    -- 자원 이름의 목록. AUTOMATIC이면 비어 있다. 자원은 설정에서 빠질 수 있어 table resource를 가리키지 않는다.
    resources          json           not null,
    time_limit_seconds int            not null,
    budget_usd         decimal(12, 6) not null,
    created_at         datetime(6)    not null,
    constraint pk_agent_version primary key (agent_name, version),
    constraint fk_agent_version_agent foreign key (agent_name) references agent (name),
    constraint ck_agent_version_selection check (selection in ('FIXED', 'ORDERED', 'AUTOMATIC'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

alter table task
    -- 맡을 에이전트. 버전은 실행할 때 정한다. null이면 이 column이 생기기 전에 접수한 작업이고, 기본 에이전트가 맡는다.
    add column agent_name varchar(50) after instruction,
    add constraint fk_task_agent foreign key (agent_name) references agent (name);

alter table task_attempt
    -- 실행한 에이전트의 버전. null이면 에이전트를 설정 파일에 적던 때의 시도다.
    add column agent_version int after agent_name,
    add constraint fk_task_attempt_agent foreign key (agent_name, agent_version) references agent_version (agent_name, version);
