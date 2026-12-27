-- 일을 하다가 사람에게 물은 것. 분석의 질문(analysis_question)은 제안과 함께 정하는 것이라 따로 둔다.
create table inquiry (
    -- 사람에게는 "Q12"로 보인다. 댓글로 답할 때 이 번호를 적는다.
    id              bigint       not null auto_increment,
    --   TASK(작업), GOAL(지시)
    subject_kind    varchar(20)  not null,
    -- 물은 것의 id. 물은 것마다 table이 달라 외래 키를 두지 않는다.
    subject_id      varchar(36)  not null,
    -- 물은 시도. 작업이 물었을 때만 있다.
    attempt_id      varchar(36),
    repo            varchar(200) not null,
    project_id      varchar(36),
    repo_key        varchar(200) generated always as (ifnull(project_id, repo)) virtual,
    -- 질문을 달고 답을 받을 이슈나 PR의 번호. 없으면 화면에서만 답한다.
    issue_number    int,
    -- 무엇을 정해야 하는지.
    question        varchar(1000) not null,
    -- 무엇을 보았고 왜 스스로 정하지 못했는지.
    background      text,
    -- 고를 수 있는 것. 문자열의 목록이다. 비어 있을 수 있다.
    options         json         not null,
    -- 추천하는 선택지의 번호. 1부터 센다.
    recommended     int,
    reason          varchar(1000),
    --   OPEN -> ANSWERED, WITHDRAWN(물은 일이 끝나거나 취소되어 답이 필요 없다)
    status          varchar(20)  not null,
    -- 사람의 답. 선택지를 골랐으면 그 글이다. 한번 적으면 바꾸지 않는다.
    answer          varchar(2000),
    answered_option int,
    -- 답한 사람의 GitHub 이름. 로그인이 없는 서버의 화면에서 답했으면 null이다.
    answered_by     varchar(100),
    asked_at        datetime(6)  not null,
    closed_at       datetime(6),
    constraint pk_inquiry primary key (id),
    constraint fk_inquiry_attempt foreign key (attempt_id) references task_attempt (id),
    constraint fk_inquiry_project foreign key (project_id) references project (id),
    constraint ck_inquiry_subject_kind check (subject_kind in ('TASK', 'GOAL')),
    constraint ck_inquiry_status check (status in ('OPEN', 'ANSWERED', 'WITHDRAWN')),
    constraint ck_inquiry_answer check ((status = 'ANSWERED') = (answer is not null)),
    constraint ck_inquiry_closed_at check ((status = 'OPEN') = (closed_at is null)),
    key ix_inquiry_subject (subject_kind, subject_id),
    key ix_inquiry_open (status, asked_at),
    key ix_inquiry_issue (repo_key, issue_number)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 사람에게 묻고 답을 기다리는 작업(ASKED). 끝나지 않은 것이라 같은 범위의 작업을 새로 맡을 수 없다.
alter table task
    drop check ck_task_status,
    modify column active tinyint generated always as (if(status in ('QUEUED', 'RUNNING', 'ASKED', 'PUSHED'), 1, null)) virtual,
    add constraint ck_task_status check (status in ('QUEUED', 'RUNNING', 'ASKED', 'PUSHED', 'PR_OPENED', 'NO_CHANGES', 'FAILED', 'CANCELED'));
