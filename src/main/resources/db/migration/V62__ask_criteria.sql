-- 완료 조건이 없는 T2 이슈는 스스로 시작하지 않고 사람에게 묻는다.
--   NEEDS_CRITERIA(완료 조건 확인 필요)
alter table issue_triage
    drop constraint ck_issue_triage_decision,
    add constraint ck_issue_triage_decision check (decision in ('WORK', 'DUPLICATE', 'ALREADY_DONE', 'OUT_OF_SCOPE', 'QUESTION', 'NEEDS_INFO', 'NEEDS_DECISION', 'NEEDS_CRITERIA')),
    -- 이슈에 사람이 쓰거나 승인한 완료 조건이 없는지. 저장소에 INTENT.md가 있을 때만 확인한다. 확인하지 않았으면 false다.
    add column lacks_criteria boolean not null default false after duplicate_of,
    -- 닫혀서 넘어갔다가 다시 열린 때. 그 전에 승인한 완료 조건은 쓰지 않는다. 닫힌 사이에 이슈의 내용이 바뀌었을 수 있다.
    add column revived_at datetime(6) after finished_at;
