-- 이 번호까지의 시도가 쓴 금액은 작업의 상한(ade.worker.task-budget-usd)에서 세지 않는다. 사람이 다시 시키면 그때의 마지막 시도로 바꾼다.
alter table task add column budget_after_attempt int not null default 0;
