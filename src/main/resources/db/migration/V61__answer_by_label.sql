-- 이슈를 분류하다가 사람에게 묻는 것도 질문(inquiry)으로 적는다. 화면과 댓글로 답하고, 답을 반영해 다시 분류한다.
--   subject_kind TRIAGE(이슈 분류). subject_id는 issue_triage의 id다.
alter table inquiry
    drop constraint ck_inquiry_subject_kind,
    add constraint ck_inquiry_subject_kind check (subject_kind in ('TASK', 'GOAL', 'TRIAGE'));

-- 사람의 답변이나 결정을 기다려 ADE가 needs-human 라벨을 붙인 이슈와 PR. 기다릴 것이 없어지면 라벨을 떼고 행을 지운다.
create table needs_human_label (
    project_id   varchar(36)  not null,
    -- 이슈나 PR의 번호.
    issue_number int          not null,
    -- 무엇을 기다리는지. 열린 질문의 번호와 사람에게 넘긴 PR의 commit이다. 예: "Q12,Q13"
    cause        varchar(500) not null,
    -- 같은 것을 기다리는 동안 라벨이 떨어져 다시 붙인 횟수.
    reattached   int          not null default 0,
    -- 라벨을 떼어도 답으로 볼 수 없는 것이라 그대로 두기로 했다. 기다리는 것이 달라지면 다시 붙인다.
    dismissed    boolean      not null default false,
    -- 사람이 먼저 붙여 둔 라벨이다. 기다릴 것이 없어져도 떼지 않는다.
    by_person    boolean      not null default false,
    -- 이때까지 쓴 댓글은 답으로 받지 않고 새로 작성해 달라고 했다. 다시 읽지 않는다.
    read_until   datetime(6)  null,
    -- 이슈나 PR이 닫혀 있는 것을 마지막으로 확인한 때. 열려 있으면 없다.
    closed_at    datetime(6)  null,
    updated_at   datetime(6)  not null,
    constraint pk_needs_human_label primary key (project_id, issue_number),
    constraint fk_needs_human_label_project foreign key (project_id) references project (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 사람이 질문에 답했지만 아직 그 답을 반영해 분류하지 못한 것. 하루 상한과 상관없이 먼저 분류한다.
alter table issue_triage add column answered boolean not null default false;
