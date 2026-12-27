-- 이슈의 제목. 작업을 보여 줄 때 GitHub를 부르지 않게 마지막으로 읽은 것을 적어 둔다.
-- 이슈 하나에 작업이 여럿일 수 있어 작업에 두지 않는다. 지워도 worker가 다시 채운다.
create table issue_title (
    -- task.repo_key와 같다. 프로젝트의 id이거나 저장소의 이름이다.
    repo_key     varchar(200) not null,
    issue_number int          not null,
    -- GitHub에서 그 이슈를 찾지 못했으면 null이다. 저장소의 이름이 바뀐 동안이거나 볼 권한이 잠시 없었을 수 있어 나중에 다시 찾는다.
    title        varchar(300),
    read_at      datetime(6)  not null,
    constraint pk_issue_title primary key (repo_key, issue_number)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
