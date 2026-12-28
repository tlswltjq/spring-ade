-- 진행 중인 목표에 사람이 도중에 더한 지시. 처음의 지시(goal.instruction)는 고치지 않는다.
create table goal_instruction (
    goal_id    varchar(36)   not null,
    -- Goal마다 1부터 센다.
    number     int           not null,
    text       varchar(4000) not null,
    -- 더한 사람의 GitHub 이름.
    added_by   varchar(100)  not null,
    created_at datetime(6)   not null,
    -- 이것을 보고 나눈 바퀴. 아직 보지 않았으면 null이다.
    round      int,
    constraint pk_goal_instruction primary key (goal_id, number),
    constraint fk_goal_instruction_goal foreign key (goal_id) references goal (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 지시가 바뀌어, 하던 것을 거기에 맞추기 시작한 때. 맞출 때까지 새로 실행하거나 병합하지 않는다. 맞추는 중이 아니면 null이다.
alter table goal add column revising_since datetime(6) after note;

--   WITHDRAWN(지시가 바뀌어 하지 않기로 했다. 작업을 취소하고 PR을 닫는다)
alter table goal_issue
    drop constraint ck_goal_issue_status,
    add constraint ck_goal_issue_status check (status in ('OPEN', 'DONE', 'DROPPED', 'WITHDRAWN'));
