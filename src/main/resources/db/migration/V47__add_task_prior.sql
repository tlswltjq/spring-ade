-- 먼저 끝나야 할 작업. 하나도 없을 수도, 여럿일 수도 있다. 모두 PR이 병합되거나 바꿀 것이 없었어야 꺼낸다. V20의 task.after_task_id를 대신한다.
create table task_prior (
    task_id  varchar(36) not null,
    -- 외래 키를 두지 않는다. 두면 뒤의 작업을 넣을 때마다 앞의 작업의 행을 잠가, 그 작업을 꺼내려던 worker가 건너뛴다. 접수할 때 있는지 확인하고, 작업은 지우지 않는다.
    prior_id varchar(36) not null,
    constraint pk_task_prior primary key (task_id, prior_id),
    -- 기다리는 작업을 지우면 남길 것이 없다. 자기 행은 넣거나 바꾸는 쪽이 이미 잠갔거나 어차피 시작하지 못하는 것이라 잠가도 된다.
    constraint fk_task_prior_task foreign key (task_id) references task (id) on delete cascade,
    -- 멈춘 작업에서 그것을 기다리는 작업을 찾는다.
    key ix_task_prior_prior (prior_id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

insert into task_prior (task_id, prior_id) select id, after_task_id from task where after_task_id is not null;

alter table task drop column after_task_id;

-- 먼저 끝나야 할 이슈의 number의 배열. 없으면 비어 있다. 언제나 이슈와 함께 읽고 이것으로 찾지 않아 table로 나누지 않는다.
alter table goal_issue add column after_numbers json after after_number;
update goal_issue set after_numbers = if(after_number is null, json_array(), json_array(after_number));
alter table goal_issue modify column after_numbers json not null, drop column after_number;
