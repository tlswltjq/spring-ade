-- 이슈의 댓글로 분석도 맡긴다. 작업을 맡겼으면 task_id, 분석을 맡겼으면 analysis_id가 있고, 맡지 못했으면 둘 다 null이다.
alter table issue_request
    add column analysis_id varchar(36) after task_id,
    add constraint fk_issue_request_analysis foreign key (analysis_id) references analysis (id),
    add constraint ck_issue_request_one check (task_id is null or analysis_id is null);
