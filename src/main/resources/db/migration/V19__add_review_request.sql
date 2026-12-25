-- PR의 댓글로 시킨 일도 CI 실패와 같은 table에 적는다. kind로 구분한다.
alter table task_fix
    drop index uq_task_fix_commit,
    --   CI(CI가 실패했다), REVIEW(사람이 PR의 댓글로 시켰다)
    add column kind varchar(20) not null default 'CI' after fix_number,
    -- CI일 때만 있다.
    modify column failed_jobs varchar(1000),
    modify column failure_log mediumtext,
    -- REVIEW일 때만 있다. 시킨 댓글의 주소와 쓴 사람. 한꺼번에 여럿을 시켰으면 마지막 것이다.
    add column request_url varchar(500) after failure_log,
    add column request_author varchar(100) after request_url,
    -- 이번에 처음 넘긴 글의 주소. 한 줄에 하나다. 여기에 있는 것을 다시 시킨 것으로 보지 않는다.
    add column request_remarks mediumtext after request_author,
    -- agent에 넘기는 대화.
    add column request_text mediumtext after request_remarks,
    add column ci_commit varchar(64) generated always as (if(kind = 'CI', head_commit, null)) virtual,
    add column active_request_url varchar(500) generated always as (if(result = 'DROPPED', null, request_url)) virtual,
    -- 같은 commit의 CI 실패를 두 번 고치지 않는다.
    add constraint uq_task_fix_ci_commit unique (task_id, ci_commit),
    -- 같은 댓글을 두 번 하지 않는다. 고치는 사이에 commit이 더해져 그만둔 것은 다시 한다.
    add constraint uq_task_fix_request unique (task_id, active_request_url),
    add constraint ck_task_fix_kind check (
        (kind = 'CI' and failed_jobs is not null and failure_log is not null and request_url is null) or
        (kind = 'REVIEW' and failed_jobs is null and request_url is not null and request_author is not null and request_remarks is not null and request_text is not null)
    );
alter table task_fix alter column kind drop default;

-- 마지막으로 PR의 댓글을 읽고 할 것이 없음을 확인한 때.
alter table pull_request add column comments_read_at datetime(6);

-- 서버가 PR에 달 댓글. 작업의 상태와 같은 트랜잭션에서 적고, 다는 것은 그 뒤에 한다. 서버가 그사이 멈춰도 빠지지 않는다.
create table pull_request_comment (
    -- 댓글에 보이지 않게 넣는다. 달기 전에 이것이 있는 댓글을 찾아 두 번 달지 않는다.
    id         varchar(36) not null,
    task_id    varchar(36) not null,
    body       mediumtext  not null,
    created_at datetime(6) not null,
    -- 아직 달지 않았으면 null이다.
    sent_at    datetime(6),
    constraint pk_pull_request_comment primary key (id),
    constraint fk_pull_request_comment_task foreign key (task_id) references task (id),
    key ix_pull_request_comment_unsent (sent_at, created_at)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
