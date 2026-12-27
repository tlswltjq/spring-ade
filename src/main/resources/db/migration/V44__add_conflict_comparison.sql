-- 기준 branch와 충돌한 PR을 worker가 기준 branch와 견준 것. 화면은 이것만 읽는다. 작업마다 마지막 것 하나만 둔다.
-- 지워도 worker가 다시 채운다. 그래서 PR의 기록을 지우면 함께 지운다.
create table conflict_comparison (
    task_id     varchar(36) not null,
    -- 견준 두 commit. GitHub에서 읽지 못했으면 null이다. pull_request.head_commit과 다르면 옛것이라 쓰지 않는다.
    base_commit varchar(64),
    head_commit varchar(64),
    -- 견준 결과(ComparedChanges). 견주지 못했으면 null이고 까닭이 failure에 있다.
    changes     json,
    failure     varchar(500),
    -- 같은 두 commit을 견주다 실패한 횟수. 끝없이 다시 하지 않게 센다.
    failures    int         not null default 0,
    compared_at datetime(6) not null,
    -- 두 branch의 마지막 commit이 견준 그대로인 것을 GitHub에서 마지막으로 본 때.
    checked_at  datetime(6) not null,
    constraint pk_conflict_comparison primary key (task_id),
    constraint fk_conflict_comparison_pull_request foreign key (task_id) references pull_request (task_id) on delete cascade,
    constraint ck_conflict_comparison_commits check ((base_commit is null) = (head_commit is null)),
    constraint ck_conflict_comparison_result check ((changes is null) = (failure is not null) and (changes is null or base_commit is not null))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
