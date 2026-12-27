-- 이슈의 제목. 작업을 보여 줄 때 GitHub를 부르지 않게 마지막으로 읽은 것을 적어 둔다.
-- 이슈 하나에 작업이 여럿일 수 있어 작업에 두지 않는다. 지워도 worker가 다시 채운다.
create table issue_title (
    -- task.repo_key와 같다. 프로젝트의 id이거나 저장소의 이름이다.
    repo_key     varchar(200) not null,
    issue_number int          not null,
    -- GitHub에 그 이슈가 없으면 null이다. 다시 묻지 않게 하려는 것이다.
    title        varchar(300),
    constraint pk_issue_title primary key (repo_key, issue_number)
) engine = InnoDB default charset = utf8mb4 collate = utf8mb4_0900_bin;
