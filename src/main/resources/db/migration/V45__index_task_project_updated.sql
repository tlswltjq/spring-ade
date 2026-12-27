-- 프로젝트마다 마지막 활동을 찾는다. 첫 화면을 5초마다 다시 읽으므로 프로젝트의 작업을 모두 훑지 않는다.
alter table task add key ix_task_project_updated (project_id, updated_at);
