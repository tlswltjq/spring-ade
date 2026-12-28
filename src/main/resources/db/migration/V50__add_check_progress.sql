-- 서버가 지금 실행하는 검증이 몇 번째인지. 검증하는 동안에만 있다. 화면에만 쓰므로 지워도 된다.
-- 검증 하나를 시작할 때마다 쓴다. task_attempt와 project_verification을 잠그지 않게 외래 키를 두지 않는다.
create table check_progress (
    -- 작업의 시도(task_attempt)나 설정의 확인(project_verification)의 id.
    owner_id   varchar(36)  not null,
    -- 1부터 센다.
    number     int          not null,
    total      int          not null,
    directory  text         not null,
    started_at datetime(6)  not null,
    constraint pk_check_progress primary key (owner_id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
