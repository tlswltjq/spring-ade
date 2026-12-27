-- 서버의 검증을 했는지와, 하나도 실행하지 않았으면 왜인지. 없으면 검증하지 않았거나 이 기록을 남기기 전의 시도다.
alter table task_attempt
    add column verified_at   datetime(6) null,
    -- 무엇을 실행할지 고를 때 본, 바뀐 파일의 수.
    add column changed_files int         null,
    -- NONE_CONFIGURED(설정에 없다), NO_MATCH(바뀐 파일에 맞는 것이 없다), NO_CHANGES(바뀐 파일이 없다)
    add column check_skip    varchar(20) null,
    -- 검증한 것을 담아 push한 commit. PR의 마지막 commit이 이것과 다르면 검증한 뒤에 바뀐 것이 있다. 없으면 push하지 않았거나 이 기록을 남기기 전의 시도다.
    add column pushed_commit varchar(64) null,
    add constraint ck_task_attempt_check_skip check (check_skip in ('NONE_CONFIGURED', 'NO_MATCH', 'NO_CHANGES'));

-- 통과한 것만이 아니라 실행하려던 것을 모두 남긴다. 전에 저장한 것은 모두 통과한 것이다.
alter table task_attempt_check
    -- PASSED, FAILED, SKIPPED(그 폴더가 없어졌다), NOT_RUN(앞의 것이 실패했거나 실행하지 못했다)
    add column outcome varchar(20)  not null default 'PASSED',
    -- 통과하지 못한 이유. 예: exit 1
    add column reason  varchar(1000) null,
    add constraint ck_task_attempt_check_outcome check (outcome in ('PASSED', 'FAILED', 'SKIPPED', 'NOT_RUN'));
