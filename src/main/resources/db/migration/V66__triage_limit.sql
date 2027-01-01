-- 분류 이슈를 지우거나 분류를 꺼도 같은 자원에서 받은 한도는 초기화될 때까지 지킨다.
alter table resource add column triage_limit_until datetime(6) null;
