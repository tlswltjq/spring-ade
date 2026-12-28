-- 병합 전 리뷰어가 고치면 된다고 돌려보낸 것(RETURNED)과, 그것을 코드를 쓴 에이전트가 고치는 일(FINDINGS). 리뷰한 글은 request_text에 있다.
alter table task_fix
    drop constraint ck_task_fix_result,
    drop constraint ck_task_fix_kind,
    add constraint ck_task_fix_result check (result in ('PUSHED', 'NO_CHANGES', 'DROPPED', 'APPROVED', 'RETURNED', 'HELD')),
    add constraint ck_task_fix_kind check (
        (kind = 'CI' and failed_jobs is not null and failure_log is not null and request_url is null and reviewer is null) or
        (kind = 'REVIEW' and failed_jobs is null and request_url is not null and request_author is not null and request_remarks is not null and request_text is not null and reviewer is null) or
        (kind = 'MERGE_REVIEW' and failed_jobs is null and request_url is null and reviewer is not null) or
        (kind = 'FINDINGS' and failed_jobs is null and request_url is null and request_text is not null and reviewer is null) or
        (kind = 'CONFLICT' and failed_jobs is null and request_url is null and reviewer is null)
    );
