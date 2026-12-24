-- 시도의 결과를 확인해 통과한 검증. PR을 나중에 열어도 본문에 적을 수 있게 남긴다.
create table task_attempt_check (
    attempt_id  varchar(36) not null,
    -- 실행한 순서. 0부터 센다.
    check_order int         not null,
    -- 저장소 안의 폴더와 그 안에서 실행한 명령. 길이는 설정에 달렸다.
    directory   text        not null,
    command     text        not null,
    constraint pk_task_attempt_check primary key (attempt_id, check_order),
    constraint fk_task_attempt_check_attempt foreign key (attempt_id) references task_attempt (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
