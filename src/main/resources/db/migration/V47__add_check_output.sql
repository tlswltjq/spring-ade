-- 통과한 검증이 찍은 글의 끝부분. 병합 전 리뷰가 테스트가 정말 돌았는지 본다. 값이 없으면 남기지 않은 것이다.
alter table task_attempt_check add column output text null;
