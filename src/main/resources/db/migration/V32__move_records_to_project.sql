-- 설정 파일로 쓰던 때의 기록을 프로젝트로 옮길 수 있게 한다.
alter table issue_request
    -- 댓글이 달린 저장소의 프로젝트. 설정 파일에 적은 저장소면 null이다.
    add column project_id varchar(36) after comment_url,
    -- 댓글의 주소에서 저장소의 이름을 뺀 것. 예: "issues/12#issuecomment-345". 저장소의 이름이 바뀌어도 이미 한 댓글을 알아본다.
    add column comment_key varchar(500) generated always as (substring_index(comment_url, '/', -2)) virtual,
    add constraint fk_issue_request_project foreign key (project_id) references project (id),
    add key ix_issue_request_project (project_id, comment_key);
-- 옮긴 프로젝트. 어디까지 읽었는지는 이제 project에 있다. 다시 옮겨도 그 뒤에 읽은 것을 되돌리지 않게 적어 둔다.
alter table issue_watch
    add column project_id varchar(36),
    add constraint fk_issue_watch_project foreign key (project_id) references project (id);
