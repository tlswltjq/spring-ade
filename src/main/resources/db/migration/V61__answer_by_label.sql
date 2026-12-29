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
    updated_at   datetime(6)  not null,
    constraint pk_needs_human_label primary key (project_id, issue_number),
    constraint fk_needs_human_label_project foreign key (project_id) references project (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
