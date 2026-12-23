-- 시도 하나가 쓴 token과 한도. 값은 CLI의 출력에서 읽는다. 비용과 한도를 읽지 못했으면 null이다. 추측해서 채우지 않는다.
alter table task_attempt
    -- 사용량을 끝까지 셌으면 1, 실행이 도중에 끊겼거나 값이 빠져 일부만 셌으면 0이다. 빠진 token 수는 0으로 센다. 사용량을 읽지 못했으면 null이다.
    add column usage_complete boolean after final_response;

-- 시도와 모델마다 한 행.
create table task_attempt_usage (
    attempt_id         varchar(36)    not null,
    model              varchar(100)   not null,
    input_tokens       bigint         not null,
    output_tokens      bigint         not null,
    cache_read_tokens  bigint         not null,
    cache_write_tokens bigint         not null,
    -- CLI가 가격표로 계산한 추정이다. 구독으로 실행하면 실제 청구액이 아니다.
    estimated_cost_usd decimal(12, 6),
    constraint pk_task_attempt_usage primary key (attempt_id, model),
    constraint fk_task_attempt_usage_attempt foreign key (attempt_id) references task_attempt (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 시도와 한도 종류마다 한 행. 구독은 사용률과 초기화 시각만 알려 준다. 남은 token 수는 알 수 없다.
create table task_attempt_quota (
    attempt_id        varchar(36)   not null,
    -- 한도의 종류. 예: five_hour, seven_day
    quota_window      varchar(50)   not null,
    -- 이 시도에서 처음 읽은 사용률과 마지막에 읽은 사용률. 1이면 다 썼다.
    first_utilization decimal(9, 6),
    last_utilization  decimal(9, 6),
    -- 마지막에 읽은 상태. 예: allowed, rejected
    status            varchar(50),
    resets_at         datetime(6),
    constraint pk_task_attempt_quota primary key (attempt_id, quota_window),
    constraint fk_task_attempt_quota_attempt foreign key (attempt_id) references task_attempt (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
