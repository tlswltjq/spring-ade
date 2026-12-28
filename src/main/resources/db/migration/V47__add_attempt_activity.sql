-- 실행 중인 시도의 agent가 마지막으로 한 일. 시도마다 마지막 것 하나만 둔다. 실행 중에만 보여 주므로 지워도 된다.
-- agent가 도는 동안 몇 초마다 쓴다. task_attempt를 잠그지 않게 외래 키를 두지 않는다. 시도를 끝내는 트랜잭션과 서로 기다리지 않는다.
create table attempt_activity (
    attempt_id   varchar(36)  not null,
    -- READ, EDIT, WRITE, SEARCH, COMMAND, OTHER
    kind         varchar(20)  not null,
    -- 파일의 경로, 찾은 말, 명령. OTHER면 도구의 이름이다. 한 줄로 줄이고 비밀 값을 가린 것이다. 알 수 없으면 null이다.
    target       varchar(300),
    -- 이 시도에서 지금까지 한 일의 수.
    action_count int          not null,
    acted_at     datetime(6)  not null,
    constraint pk_attempt_activity primary key (attempt_id),
    constraint ck_attempt_activity_kind check (kind in ('READ', 'EDIT', 'WRITE', 'SEARCH', 'COMMAND', 'OTHER'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
