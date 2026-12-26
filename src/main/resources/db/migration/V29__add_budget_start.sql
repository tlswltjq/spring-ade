-- 이 번호까지의 시도가 쓴 금액은 작업의 상한(ade.worker.task-budget-usd)에서 세지 않는다. 사람이 다시 시키면 그때의 마지막 시도로 바꾼다.
alter table task add column budget_after_attempt int not null default 0;

-- 전에는 다시 시킨 때를 적지 않았다. 이미 쓴 것 때문에 기다리던 작업이 멈추지 않게 지금부터 센다.
update task t join (select task_id, max(attempt_number) as last_attempt from task_attempt group by task_id) a on a.task_id = t.id
   set t.budget_after_attempt = a.last_attempt;
