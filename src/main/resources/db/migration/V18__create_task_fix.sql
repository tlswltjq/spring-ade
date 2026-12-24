-- CI가 실패한 PR을 고치는 일. 작업이 PR을 연 뒤에 같은 작업을 다시 실행한다. 고칠 commit마다 한 행이다.
create table task_fix (
    task_id     varchar(36)   not null,
    -- 1부터 센다. 이슈를 맡은 첫 일은 0이고 행이 없다.
    fix_number  int           not null,
    -- CI가 실패한 commit. PR의 마지막 commit이 이것일 때만 고친다.
    head_commit varchar(64)   not null,
    -- 실패한 job의 이름. 여럿이면 쉼표로 잇는다.
    failed_jobs varchar(1000) not null,
    -- 실패한 job의 로그 끝부분. agent에 넘긴다.
    failure_log mediumtext    not null,
    created_at  datetime(6)   not null,
    --   PUSHED(고친 commit을 더했다), NO_CHANGES(고칠 것이 없었다), DROPPED(그사이 PR이 끝났거나 commit이 더해졌다)
    -- 아직 끝나지 않았거나 작업이 FAILED나 CANCELED로 끝났으면 null이다. 다시 맡기면 이어서 한다.
    result      varchar(20),
    finished_at datetime(6),
    constraint pk_task_fix primary key (task_id, fix_number),
    -- 같은 실패를 두 번 고치지 않는다.
    constraint uq_task_fix_commit unique (task_id, head_commit),
    constraint fk_task_fix_task foreign key (task_id) references task (id),
    constraint ck_task_fix_result check (result in ('PUSHED', 'NO_CHANGES', 'DROPPED')),
    constraint ck_task_fix_finished_at check ((result is null) = (finished_at is null))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 지금 하는(또는 마지막으로 한) 일. 0이면 이슈를 맡은 첫 일이고, 아니면 task_fix의 fix_number다.
alter table task add column fix_number int not null default 0;
-- 이 시도가 한 일. 작업의 값과 다르면 앞의 일을 한 시도라, 결과를 이어 쓰지 않는다.
alter table task_attempt add column fix_number int not null default 0;

alter table pull_request
    -- 마지막 commit의 CI. RUNNING, PASSED, FAILED, STOPPED(취소됐거나 승인을 기다린다). 아직 없으면 null이다.
    add column ci_status varchar(20) after head_commit,
    add constraint ck_pull_request_ci_status check (ci_status in ('RUNNING', 'PASSED', 'FAILED', 'STOPPED'));
