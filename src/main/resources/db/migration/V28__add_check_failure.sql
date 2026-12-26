-- 통과하지 못한 검증과 그 출력. 다음 시도의 agent에 알려 주어 이어서 고치게 한다.
-- 결과를 버린 시도(rejected) 가운데 검증에 실패한 것에만 있다. push하면 안 되는 것이 들어 버린 결과는 이어 쓰지 않는다.
alter table task_attempt add column check_failure mediumtext null after rejected;
