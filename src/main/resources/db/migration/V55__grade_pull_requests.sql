-- 병합 전 리뷰어가 PR에 매기는 등급과, 규칙에 걸린 PR을 사람에게 보내기 전에 한 번 더 하는 깊은 리뷰.
alter table task_fix
    drop constraint ck_task_fix_result,
    -- 깊은 리뷰를 하게 된 까닭. 첫 리뷰와 다른 고치기에는 없다.
    add column deep_for varchar(1000) after base_branch,
    -- 리뷰어가 매긴 등급. T3과 T4는 목표의 PR이 아니면 사람이 정한다. 적지 않았거나 이 버전 전의 리뷰면 null이다.
    add column grade varchar(2) after result,
    -- ESCALATED: 코드는 통과했지만 등급이 높아 사람에게 넘겼다.
    add constraint ck_task_fix_result check (result in ('PUSHED', 'NO_CHANGES', 'DROPPED', 'APPROVED', 'ESCALATED', 'RETURNED', 'HELD')),
    add constraint ck_task_fix_grade check (grade in ('T1', 'T2', 'T3', 'T4')),
    add constraint ck_task_fix_deep_for check (deep_for is null or kind = 'MERGE_REVIEW');
