-- 바꿀 것이 없었다(NO_CHANGES)는 말을 서버가 어디까지 확인했는지. 이 값이 없는 것은 그전에 끝난 작업이거나 Goal을 나누는 작업이고, 전처럼 끝난 것으로 본다.
alter table task
    --   CONFIRMED(이미 되어 있고, 근거로 든 파일의 검증이 통과했다), UNCHECKED(근거로 든 파일은 있지만 맞는 검증이 없다),
    --   EXPLAINED(코드로 확인할 것이 없는 답이다), UNCONFIRMED(확인하지 못했다), ACCEPTED(EXPLAINED나 UNCONFIRMED를 사람이 끝난 것으로 했다)
    -- EXPLAINED와 UNCONFIRMED면 이 작업을 기다리는 작업을 시작하지 않는다.
    add column no_change_result varchar(20) after status,
    -- 서버가 무엇을 확인했거나 확인하지 못했는지. 사람이 끝난 것으로 해도 그대로 둔다.
    add column no_change_note text after no_change_result,
    -- agent가 적은 까닭.
    add column no_change_reason text after no_change_note,
    -- agent가 근거로 든 것 가운데 시작한 commit에 있는 것. 한 줄에 하나다.
    add column no_change_evidence text after no_change_reason,
    -- 끝난 것으로 한 사람의 GitHub 이름. 로그인이 없는 서버에서 했으면 null이다.
    add column no_change_accepted_by varchar(100) after no_change_evidence,
    -- 뒤의 작업은 이때부터 시작할 수 있다. updated_at은 작업이 끝난 때 그대로 둔다.
    add column no_change_accepted_at datetime(6) after no_change_accepted_by,
    add constraint ck_task_no_change_result check (no_change_result in ('CONFIRMED', 'UNCHECKED', 'EXPLAINED', 'UNCONFIRMED', 'ACCEPTED')),
    add constraint ck_task_no_change_status check (no_change_result is null or status = 'NO_CHANGES'),
    add constraint ck_task_no_change_accepted check (coalesce(no_change_result = 'ACCEPTED', false) = (no_change_accepted_at is not null));

-- agent가 바꾼 파일이 없는 것을 보고 검증을 시작했다. 검증하다가 서버가 멈추면 작업 공간에 검증이 만든 파일이 남는다. 이어 갈 때 그것을 agent가 고친 것으로 알고 PR을 열지 않게 한다.
alter table task_attempt add column found_no_changes boolean not null default false after rejected;
