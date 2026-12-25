-- 먼저 끝나야 할 작업. 그 작업의 PR이 병합되거나 바꿀 것이 없었어야 꺼낸다. 없으면 null이다.
-- 외래 키를 두지 않는다. 두면 뒤의 작업을 넣을 때마다 앞의 작업의 행을 잠가, 그 작업을 꺼내려던 worker가 건너뛴다. 접수할 때 있는지 확인하고, 작업은 지우지 않는다.
alter table task add column after_task_id varchar(36) after agent_name;
