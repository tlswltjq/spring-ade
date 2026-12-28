-- ADE의 작업이 열지 않은 PR(사람이나 다른 에이전트가 연 것)도 맡아 판정한다(ade.mode=app). PR마다 작업을 하나 붙이고, 그 작업은 코드를 고치지 않는다.
alter table task
    drop constraint ck_task_kind,
    --   REVIEW(밖에서 연 PR을 판정한다. issue_number는 그 PR의 번호고, 처음부터 PR_OPENED다)
    add constraint ck_task_kind check (kind in ('CHANGE', 'PLAN', 'REVIEW'));

alter table project_auto_merge
    -- 밖에서 연 PR을 어디까지 맡는지. 스스로 병합하는 것(enabled)과 따로 켠다.
    --   OFF(맡지 않는다), REVIEW(판정만 한다)
    add column outside varchar(20) not null default 'OFF' after goal_only,
    add constraint ck_project_auto_merge_outside check (outside in ('OFF', 'REVIEW')),
    drop constraint ck_project_auto_merge_reviewer,
    add constraint ck_project_auto_merge_reviewer check ((not enabled and outside = 'OFF') or reviewer is not null);

alter table task_fix
    -- 밖에서 연 PR을 리뷰할 때 견준 기준 branch. 지금의 기준 branch(task.base_branch)와 다르면 그 판정을 쓰지 않는다. 다른 고치기에는 없다.
    add column base_branch varchar(200) after reviewer;

alter table auto_merge
    drop constraint ck_auto_merge_status,
    --   RETURNED(PR을 올린 쪽이 고치기를 기다린다. 밖에서 연 PR에만 있다)
    add constraint ck_auto_merge_status check (status in ('WAITING', 'ACTIVE', 'HELD', 'RETURNED', 'MERGING', 'MERGED'));

alter table task_attempt
    drop constraint ck_task_attempt_check_skip,
    --   OUTSIDE(밖에서 연 PR이라 서버에서 실행하지 않는다)
    add constraint ck_task_attempt_check_skip check (check_skip in ('NONE_CONFIGURED', 'NO_MATCH', 'NO_CHANGES', 'OUTSIDE'));
