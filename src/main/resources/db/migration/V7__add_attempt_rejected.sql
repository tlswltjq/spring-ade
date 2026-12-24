-- agent는 끝났지만 그 결과를 쓰지 않기로 한 시도. 검증을 통과하지 못했거나, push하면 안 되는 것이 들어 있었거나, GitHub가 거절했다.
-- 작업을 이어 가거나 다시 맡길 때, 이 시도의 작업 공간을 다시 쓰지 않고 새로 실행한다.
alter table task_attempt add column rejected boolean not null default false after usage_complete;

-- 앞서 실패한 작업의 결과가 왜 쓰이지 않았는지는 알 수 없다. agent의 token이 들어 있었을 수도 있으므로 다시 쓰지 않는다.
-- 작업에 적은 이유는 다시 맡기면 지워지므로 시도에도 남긴다.
update task_attempt a join task t on t.id = a.task_id set a.rejected = true, a.failure_reason = t.failure_reason
 where t.status = 'FAILED' and a.status = 'SUCCEEDED';
