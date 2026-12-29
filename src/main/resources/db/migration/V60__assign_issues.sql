-- `ade` 라벨로 ADE에 맡긴 이슈. 라벨을 붙일 때마다 한 행이고, 같은 라벨로는 작업을 한 번만 시작한다. 뗐다가 다시 붙이면 새로 맡긴 것이다.
create table issue_assignment (
    -- 앱이 만든 값("asg_" + 16진수 32자).
    id             varchar(36)  not null,
    project_id     varchar(36)  not null,
    -- GitHub의 "owner/name".
    repo           varchar(200) not null,
    issue_number   int          not null,
    -- 라벨을 붙인 때. GitHub의 시각이다.
    labeled_at     datetime(6)  not null,
    -- 라벨을 붙인 사람의 GitHub 이름. ADE가 스스로 붙였으면 null이다.
    labeled_by     varchar(100),
    -- 라벨을 붙인 사람이 본 이슈의 등급. 등급 라벨이 없었거나 `ade`보다 나중에 붙었으면 null이다.
    grade          varchar(2),
    -- 저장소에 쓰기 권한이 없는 사람의 이슈면 라벨을 붙인 사람이 승인한 제목과 본문. 그 뒤에 고쳐도 이것으로 작업한다.
    approved_title varchar(300),
    approved_body  mediumtext,
    -- 시작한 작업. 시작하지 않았으면 null이고 이유가 있다. 외래 키를 두지 않는 것은 goal_round의 task_id와 같은 까닭이다.
    task_id        varchar(36),
    refusal        varchar(500),
    -- 작업을 라벨에서 푼 때. 라벨을 떼어 취소했거나 사람이 화면에서 다시 시도했다. 그 뒤로는 라벨이 없어도 취소하지 않는다.
    released_at    datetime(6),
    created_at     datetime(6)  not null,
    constraint pk_issue_assignment primary key (id),
    constraint uq_issue_assignment_label unique (project_id, issue_number, labeled_at),
    constraint fk_issue_assignment_project foreign key (project_id) references project (id),
    constraint ck_issue_assignment_grade check (grade in ('T1', 'T2', 'T3', 'T4')),
    constraint ck_issue_assignment_approved check ((approved_title is null) = (approved_body is null)),
    constraint ck_issue_assignment_result check ((task_id is null) <> (refusal is null)),
    key ix_issue_assignment_task (task_id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
