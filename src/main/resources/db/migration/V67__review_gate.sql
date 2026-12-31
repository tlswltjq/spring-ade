create table review_gate (
    seq bigint auto_increment primary key,
    task_id varchar(36) not null,
    token varchar(36) not null unique,
    snapshot mediumtext not null,
    published boolean not null default false,
    error varchar(400),
    created_at datetime(6) not null,
    index (task_id, seq),
    foreign key (task_id) references task(id) on delete cascade
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
