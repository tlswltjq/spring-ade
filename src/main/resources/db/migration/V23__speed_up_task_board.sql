-- 현황 화면이 작업을 세고 찾을 때 끝난 작업을 모두 훑지 않게 한다. 화면은 5초마다 다시 읽는다.
alter table task
    -- 저장소와 상태마다 센다.
    add key ix_task_repo_status (repo, status),
    -- 마지막으로 바뀐 것부터 한 쪽만 읽는다.
    add key ix_task_updated_at (updated_at);
