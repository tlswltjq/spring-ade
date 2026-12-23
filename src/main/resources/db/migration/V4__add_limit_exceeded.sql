-- 시도의 끝난 상태에 LIMIT_EXCEEDED를 더한다. 실행에 쓴 계정의 사용 한도에 걸렸다는 뜻이다.
alter table task_attempt
    drop check ck_task_attempt_status,
    add constraint ck_task_attempt_status
        check (status in ('RUNNING', 'SUCCEEDED', 'FAILED', 'TIMED_OUT', 'LIMIT_EXCEEDED', 'INTERRUPTED'));
