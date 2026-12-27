-- 스스로 병합한 뒤의 일. 기준 branch의 CI가 실패하면 자동 병합을 멈추고 되돌리는 PR을 연다.

alter table project_auto_merge
    -- 서버가 멈춘 이유. 사람이 다시 켜면 지운다.
    add column halted_reason varchar(500) after enabled;

alter table auto_merge
    -- 병합한 commit의 CI. 스스로 병합한 것(MERGED)에만 있다.
    --   WATCHING(보고 있다), PASSED(통과했다), FAILED(실패해 멈췄다), UNKNOWN(CI가 없거나 취소돼 알 수 없다)
    add column after_status varchar(20) after merge_commit,
    -- 되돌리는 PR의 주소. FAILED일 때만 있다.
    add column revert_url varchar(500) after after_status,
    -- 되돌리는 PR을 만들지 못한 이유. 있으면 다시 하지 않는다.
    add column revert_failure varchar(500) after revert_url,
    -- 다음에 볼 때. 하지 못했으면 뒤로 미뤄 다른 것을 막지 않는다.
    add column next_check_at datetime(6) after revert_failure,
    -- 이때부터 하지 못하고 있다. 해내면 지운다.
    add column failing_since datetime(6) after next_check_at,
    add constraint ck_auto_merge_after check (after_status is null or (status = 'MERGED' and after_status in ('WATCHING', 'PASSED', 'FAILED', 'UNKNOWN'))),
    add constraint ck_auto_merge_revert check ((revert_url is null and revert_failure is null) or after_status = 'FAILED');
