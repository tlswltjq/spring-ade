-- 이슈 하나를 작업 여럿으로 나눠 맡길 수 있게 한다. 작업은 이제 "이슈의 이 범위를 PR 하나로 만드는 일"이다.
-- 바꿀 것이 없어 끝난 상태 NO_CHANGES도 더한다. 끝난 상태라 active는 null이 된다(V1의 계산식을 그대로 쓴다).
alter table task
    -- 이슈에서 맡은 범위의 짧은 이름. 빈 문자열이면 이슈 전체다.
    -- null을 쓰지 않는다. 유일 제약에서 null은 서로 겹치지 않아, 이슈 전체를 맡긴 작업이 여럿 생긴다.
    add column scope varchar(50) not null default '' after issue_number,
    -- agent에 이슈 내용과 함께 넘길 지시. 없으면 null이다.
    add column instruction varchar(4000) after scope,
    drop index uq_task_active,
    -- 같은 저장소, 이슈, 범위에 진행 중인 작업은 하나다.
    add constraint uq_task_active unique (repo, issue_number, scope, active),
    drop check ck_task_status,
    add constraint ck_task_status check (status in ('QUEUED', 'RUNNING', 'PUSHED', 'PR_OPENED', 'NO_CHANGES', 'FAILED'));
