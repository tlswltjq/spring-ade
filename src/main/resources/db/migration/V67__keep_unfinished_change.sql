-- 구현 시간이 초과된 작업의 미완성 변경분을 프로젝트에서 켠 경우에만 보관한다.
-- 행이 없으면 끈 것이다. 저장할 때 이 행을 잠그고 용량을 센다. project의 행을 혼자 잠그면 worker와 서로를 기다릴 수 있어 따로 둔다.
create table unfinished_setting (
    project_id varchar(36) not null,
    kept       boolean     not null,
    constraint pk_unfinished_setting primary key (project_id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 시도마다 하나다. 실패를 저장하는 트랜잭션에서 함께 적으므로, 적히지 않은 보관본은 내려받을 수 없다.
create table unfinished_change (
    attempt_id  varchar(36)  not null,
    task_id     varchar(36)  not null,
    project_id  varchar(36)  not null,
    -- STORED, NO_CHANGES, REJECTED, FAILED, EXPIRED, DELETED
    status      varchar(20)  not null,
    -- 보관하지 못한 이유. 파일의 경로나 내용은 적지 않는다.
    reason      varchar(500),
    -- patch를 적용할 commit. STORED였던 것에만 있다.
    base_commit varchar(64),
    -- 암호화하기 전의 크기.
    size_bytes  int          not null,
    -- 암호화한 patch. STORED일 때만 있다.
    content     mediumblob,
    created_at  datetime(6)  not null,
    expires_at  datetime(6),
    constraint pk_unfinished_change primary key (attempt_id),
    constraint ck_unfinished_change_status check (status in ('STORED', 'NO_CHANGES', 'REJECTED', 'FAILED', 'EXPIRED', 'DELETED')),
    key ix_unfinished_change_task (task_id, created_at),
    key ix_unfinished_change_project (project_id, status),
    key ix_unfinished_change_expiry (status, expires_at)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
