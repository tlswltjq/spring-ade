-- 작업이 연 PR. 작업의 상태는 실행이 어디까지 갔는지를, 여기는 PR이 어떻게 됐는지를 적는다. GitHub에서 읽은 값이다.
create table pull_request (
    -- 작업 하나는 PR을 최대 하나 만든다.
    task_id        varchar(36) not null,
    pr_number      int         not null,
    --   OPEN -> MERGED, CLOSED(병합하지 않고 닫음). 끝난 뒤에는 다시 읽지 않는다.
    state          varchar(20) not null,
    -- PR의 마지막 commit. 아직 읽지 않았으면 null이다.
    head_commit    varchar(64),
    -- 서버가 만들지 않은 commit의 수. 기준 branch를 합친 것은 세지 않는다.
    person_commits int         not null,
    opened_at      datetime(6) not null,
    ended_at       datetime(6),
    -- 마지막으로 GitHub에서 읽으려 한 때. 오래된 것부터 읽는다.
    checked_at     datetime(6),
    constraint pk_pull_request primary key (task_id),
    constraint fk_pull_request_task foreign key (task_id) references task (id),
    constraint ck_pull_request_state check (state in ('OPEN', 'MERGED', 'CLOSED')),
    constraint ck_pull_request_ended_at check ((state = 'OPEN') = (ended_at is null)),
    key ix_pull_request_check (state, checked_at)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 이미 연 PR도 따라간다. 연 때는 GitHub에서 읽을 때까지 PR_OPENED가 된 때로 둔다.
insert into pull_request (task_id, pr_number, state, person_commits, opened_at)
select id, substring_index(pr_url, '/', -1), 'OPEN', 0, updated_at from task where status = 'PR_OPENED' and pr_url regexp '/[0-9]{1,9}$';
