-- PR이 기준 branch와 충돌해 병합할 수 없는지. GitHub에서 읽은 것이다.
alter table pull_request add column conflicted boolean not null default false after ci_status;
