-- 이슈 하나를 범위로 나눠 작업 여럿으로 맡긴다. 작업 하나는 PR을 최대 하나 만든다.
-- 끝난 상태 NO_CHANGES를 더한다. agent가 정상으로 끝났고 바꿀 것이 없었다는 뜻이다. active의 계산식에 없으므로 끝난 작업이다.
alter table task
    -- 범위의 짧은 이름. 이슈 전체면 빈 문자열이다. null은 유일 제약에서 서로 겹치지 않아 쓰지 않는다.
    add column scope varchar(50) not null default '' after issue_number,
    -- agent에 이슈 내용과 함께 넘길 지시. 없으면 null이다.
    add column instruction varchar(4000) after scope,
    drop index uq_task_active,
    -- 진행 중인 작업은 저장소, 이슈, 범위마다 하나다. 동시에 접수해도 하나만 남는다.
    add constraint uq_task_active unique (repo, issue_number, scope, active),
    drop check ck_task_status,
    add constraint ck_task_status check (status in ('QUEUED', 'RUNNING', 'PUSHED', 'PR_OPENED', 'NO_CHANGES', 'FAILED'));
