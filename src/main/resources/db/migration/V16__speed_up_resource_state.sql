-- 자원의 지금 상태를 읽을 때 지난 시도를 모두 훑지 않게 한다. 작업을 꺼낼 때마다 자원의 행을 잠근 채로 읽는다.

-- 쓴 금액이 있는 것만 index에서 읽어 더한다.
alter table task_attempt add key ix_task_attempt_charged (resource_name, charged_usd);
alter table analysis add key ix_analysis_charged (resource_name, charged_usd);

-- 자원과 한도의 종류마다 마지막에 읽은 것을 바로 찾는다. 둘 다 시도의 값과 같다. 끝난 시도에서만 한도를 읽고, 끝난 시도의 이 값은 바뀌지 않는다.
alter table task_attempt_quota
    add column resource_name varchar(100) after resets_at,
    add column finished_at   datetime(6) after resource_name;

update task_attempt_quota q join task_attempt a on a.id = q.attempt_id set q.resource_name = a.resource_name, q.finished_at = a.finished_at;

alter table task_attempt_quota
    modify column resource_name varchar(100) not null,
    modify column finished_at   datetime(6) not null,
    add key ix_task_attempt_quota_last (resource_name, quota_window, finished_at);
