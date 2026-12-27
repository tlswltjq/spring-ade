-- 병합한 commit이 기준 branch에서 돈 CI를, 사람이 병합한 PR에도 적는다. 지금까지는 서버가 병합한 PR(auto_merge)에만 있었다.

alter table pull_request
    -- 기준 branch에 생긴 commit.
    add column merge_commit varchar(64) after ended_at,
    -- 그 commit의 CI. auto_merge.after_status와 같은 값이다. 이 column을 더하기 전에 사람이 병합한 PR에는 없고, 보지도 않는다.
    add column after_status varchar(20) after merge_commit,
    -- 병합한 때. 이때부터 CI를 얼마나 기다렸는지 센다.
    add column after_since datetime(6) after after_status,
    -- 다음에 볼 때. 더 보지 않으면 없다. FAILED면 기준 branch가 다시 통과했는지 볼 때다.
    add column after_next_check_at datetime(6) after after_since,
    -- 이때부터 GitHub에 닿지 못하고 있다. 닿으면 지운다.
    add column after_failing_since datetime(6) after after_next_check_at,
    -- 실패한 뒤 기준 branch의 CI가 다시 통과한 것을 본 때.
    add column after_recovered_at datetime(6) after after_failing_since,
    add constraint ck_pull_request_after check (after_status in ('WATCHING', 'PASSED', 'FAILED', 'UNKNOWN')),
    add constraint ck_pull_request_after_since check ((after_status is null) = (after_since is null)),
    add constraint ck_pull_request_after_recovered check (after_recovered_at is null or after_status = 'FAILED'),
    add key ix_pull_request_after (after_status, after_next_check_at);

-- 서버가 병합한 것은 앞에서 본 결과를 옮긴다. 도는 중인 것은 MergeWatcher가 이어서 보고 적는다.
-- 실패한 것은 지금 고쳐졌는지 다시 본다. 병합한 지 오래됐으면 한 번 보고 그만둔다(BaseCiWatcher). 고쳐진 것을 이미 보아 되돌리지 않은 것은 고쳐졌다고 적는다.
update pull_request p join auto_merge a on a.task_id = p.task_id
   set p.merge_commit = a.merge_commit, p.after_status = a.after_status, p.after_since = a.updated_at,
       p.after_recovered_at = case when a.after_status = 'FAILED' and a.revert_failure = '그사이 기준 branch의 CI가 다시 통과했습니다.' then a.updated_at end,
       p.after_next_check_at = case when a.after_status = 'FAILED' and not coalesce(a.revert_failure = '그사이 기준 branch의 CI가 다시 통과했습니다.', false) then utc_timestamp(6) end
 where a.after_status is not null;
