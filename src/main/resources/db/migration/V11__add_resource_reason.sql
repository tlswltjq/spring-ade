alter table task_attempt
    -- 그 자원을 고른 이유. null이면 이 column이 생기기 전의 시도다.
    add column resource_reason varchar(1000) after resource_name;
