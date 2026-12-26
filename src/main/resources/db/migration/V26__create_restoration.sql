-- 이 DB를 백업에서 되살린 때. 되살리는 명령(deploy/ade)이 적는다. 백업한 뒤의 일은 여기에 없고 GitHub에만 있다.
create table restoration (
    restored_at datetime(6) not null,
    -- 되살린 뒤 처음 켠 서버가 기다리던 일을 정리한 때. 아직이면 null이다.
    settled_at  datetime(6),
    constraint pk_restoration primary key (restored_at)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;

-- 되살린 작업 가운데, 그사이 PR을 열었는지 아직 GitHub에서 확인하지 않은 것. 확인할 때까지 꺼내지 않는다.
create table restored_task (
    task_id varchar(36) not null,
    constraint pk_restored_task primary key (task_id),
    constraint fk_restored_task_task foreign key (task_id) references task (id)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
