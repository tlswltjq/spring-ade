-- 규칙에 맞는 PR을 서버가 병합한다(ade.mode=app).

-- 프로젝트마다의 규칙. 행이 없으면 꺼져 있다. 저장하면 바로 따른다. project_revision과 달리 이미 접수한 작업의 PR도 지금의 규칙을 따른다.
create table project_auto_merge (
    project_id      varchar(36) not null,
    enabled         boolean     not null,
    -- 병합하기 전에 리뷰할 에이전트. 켜려면 있어야 한다.
    reviewer        varchar(50),
    -- MERGE, SQUASH
    merge_method    varchar(20) not null,
    -- 바뀐 파일과 줄(더한 것과 지운 것)이 이보다 많으면 사람에게 넘긴다.
    max_files       int         not null,
    max_lines       int         not null,
    -- 바뀌면 사람에게 넘길 파일의 모양. 한 줄에 하나다. 늘 넘기는 것(AutoMergeRules)은 적지 않는다.
    protected_paths text        not null,
    -- 저장할 때마다 하나씩 는다.
    version         int         not null,
    updated_at      datetime(6) not null,
    constraint pk_project_auto_merge primary key (project_id),
    constraint fk_project_auto_merge_project foreign key (project_id) references project (id),
    constraint ck_project_auto_merge_reviewer check (not enabled or reviewer is not null),
    constraint ck_project_auto_merge_method check (merge_method in ('MERGE', 'SQUASH'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- PR마다 자동 병합이 어디까지 왔는지. 켜져 있을 때 본 PR에만 있다.
create table auto_merge (
    task_id        varchar(36) not null,
    --   WAITING(CI나 앞의 PR을 기다린다), ACTIVE(이 프로젝트에서 지금 병합하려는 PR이다),
    --   HELD(사람에게 넘겼다), MERGING(GitHub에 병합을 시켰고 결과를 모른다), MERGED(서버가 병합했다)
    status         varchar(20) not null,
    -- 마지막으로 본 PR의 commit과 그것을 처음 본 때.
    head_commit    varchar(64) not null,
    head_since     datetime(6) not null,
    -- 왜 그 상태인지. 사람이 읽는다.
    reason         varchar(500),
    -- PR에 마지막으로 알린 것. 같은 commit에서 같은 이유를 두 번 알리지 않는다.
    notified       varchar(600),
    -- 어느 규칙으로 보았는지.
    policy_version int         not null,
    -- MERGED일 때만 있다.
    merge_commit   varchar(64),
    updated_at     datetime(6) not null,
    constraint pk_auto_merge primary key (task_id),
    constraint fk_auto_merge_task foreign key (task_id) references task (id),
    constraint ck_auto_merge_status check (status in ('WAITING', 'ACTIVE', 'HELD', 'MERGING', 'MERGED'))
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 병합하기 전의 리뷰도 PR을 연 작업이 한 번 더 도는 일이다. 고치지 않고 보기만 한다.
--   kind MERGE_REVIEW. result APPROVED(병합해도 된다), HELD(사람에게 넘긴다)
alter table task_fix
    drop constraint ck_task_fix_kind,
    drop constraint ck_task_fix_result,
    -- 리뷰할 에이전트. MERGE_REVIEW일 때만 있다.
    add column reviewer varchar(50) after request_text,
    -- 리뷰한 글이나 리뷰를 끝내지 못한 이유.
    add column report mediumtext after result,
    add constraint ck_task_fix_result check (result in ('PUSHED', 'NO_CHANGES', 'DROPPED', 'APPROVED', 'HELD')),
    add constraint ck_task_fix_kind check (
        (kind = 'CI' and failed_jobs is not null and failure_log is not null and request_url is null and reviewer is null) or
        (kind = 'REVIEW' and failed_jobs is null and request_url is not null and request_author is not null and request_remarks is not null and request_text is not null and reviewer is null) or
        (kind = 'MERGE_REVIEW' and failed_jobs is null and request_url is null and reviewer is not null)
    );
