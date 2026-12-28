-- 사람이 쓴 이슈에서 시작한 목표면 true다("/ade 목표"). 서버가 만든 이슈가 아니라, 멈춰도 닫지 않고 끝난 뒤에는 보통 이슈로 돌아간다.
alter table goal add column issue_adopted boolean not null default false after issue_closed_at;
