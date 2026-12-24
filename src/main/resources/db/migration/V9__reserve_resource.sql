-- 실행에 쓰는 자원(구독, API key). 설정에 적은 이름만 둔다. token과 나머지 설정값은 DB에 두지 않는다.
-- 자리와 예산을 예약할 때 이 행을 잠가, 같은 자원의 예약이 한 번에 하나씩 되게 한다.
create table resource (
    name       varchar(100) not null,
    created_at datetime(6)  not null,
    constraint pk_resource primary key (name)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 실행 중인 시도 하나가 자원의 자리 하나를 차지한다. 예산이 있는 자원이면 금액도 예약한다.
alter table task_attempt
    -- 시작할 때 예약한 금액. 예산이 없는 자원(구독)이면 없다.
    add column reserved_usd decimal(12, 6) after usage_complete,
    -- 끝난 뒤 예산에서 뺀 금액. 쓴 양을 모르면 예약한 금액이다. 실행 중이거나 예산이 없는 자원이면 없다.
    add column charged_usd decimal(12, 6) after reserved_usd,
    add key ix_task_attempt_resource (resource_name, status);

-- 앞서 API key로 쓴 금액도 예산에서 뺀다. 쓴 양을 읽지 못한 시도는 알 수 없어 비워 둔다.
update task_attempt a
   set a.charged_usd = (select sum(u.estimated_cost_usd) from task_attempt_usage u where u.attempt_id = a.id)
 where a.billing = 'API_KEY' and a.status <> 'RUNNING';
