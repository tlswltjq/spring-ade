-- 분석의 목록을 볼 때 쌓인 분석과 제안을 모두 훑지 않게 한다. 화면은 5초마다 다시 읽는다.
alter table analysis
    -- 새로 맡긴 것부터 한 쪽만 읽는다.
    add key ix_analysis_created_at (created_at, id);
alter table analysis_proposal
    -- 아직 정하지 않은 제안(decision이 null)이 있는 분석을 찾는다.
    add key ix_analysis_proposal_decision (decision, analysis_id);
