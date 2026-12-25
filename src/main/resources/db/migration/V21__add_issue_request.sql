-- 서버가 다는 댓글을 이슈에도 단다. GitHub는 PR도 이슈로 다뤄 번호가 겹치지 않는다. 작업이 되지 못한 요청에도 답하므로 작업 대신 이슈의 번호를 적는다.
alter table pull_request_comment rename to reply;
alter table reply
    add column repo varchar(200) after task_id,
    add column issue_number int after repo;
update reply r join task t on t.id = r.task_id join pull_request p on p.task_id = r.task_id set r.repo = t.repo, r.issue_number = p.pr_number;
alter table reply
    drop foreign key fk_pull_request_comment_task,
    drop column task_id,
    modify column repo varchar(200) not null,
    modify column issue_number int not null,
    rename index ix_pull_request_comment_unsent to ix_reply_unsent;

-- 저장소마다 이슈의 댓글을 어디까지 읽었는지.
create table issue_watch (
    -- GitHub의 "owner/name".
    repo       varchar(200) not null,
    -- 처음 본 때. 그전에 쓴 댓글에는 움직이지 않는다.
    started_at datetime(6)  not null,
    -- 읽은 댓글이 마지막으로 바뀐 때. GitHub의 시각이다.
    read_until datetime(6)  not null,
    constraint pk_issue_watch primary key (repo)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 이슈의 댓글로 맡긴 것. 작업의 접수와 같은 트랜잭션에서 적는다. 댓글 하나를 한 번만 한다.
create table issue_request (
    comment_url  varchar(500) not null,
    -- 맡지 못했으면 null이다.
    task_id      varchar(36),
    created_at   datetime(6)  not null,
    constraint pk_issue_request primary key (comment_url),
    constraint fk_issue_request_task foreign key (task_id) references task (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
