-- 사람이 멈춘 작업과 시도(CANCELED). 끝난 상태다. active의 계산식에 없으므로 같은 범위의 작업을 새로 맡길 수 있다.
alter table task
    -- RUNNING인 작업의 취소. 그 밖의 상태에서는 늘 AVAILABLE이다.
    --   AVAILABLE 취소할 수 있다
    --   REQUESTED 취소를 받았다. 이 작업이 갈 수 있는 곳은 CANCELED뿐이다.
    --   CLOSED    push를 시작해 취소할 수 없다
    add column cancel_state varchar(20) not null default 'AVAILABLE' after status,
    add constraint ck_task_cancel_state check (cancel_state = 'AVAILABLE' or (status = 'RUNNING' and cancel_state in ('REQUESTED', 'CLOSED'))),
    drop check ck_task_status,
    add constraint ck_task_status check (status in ('QUEUED', 'RUNNING', 'PUSHED', 'PR_OPENED', 'NO_CHANGES', 'FAILED', 'CANCELED'));

alter table task_attempt
    drop check ck_task_attempt_status,
    add constraint ck_task_attempt_status
        check (status in ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'LIMIT_EXCEEDED', 'INTERRUPTED', 'CANCELED'));
