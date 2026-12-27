-- 제안 없이 질문만 낸 분석도 사람이 할 일이다. 답하고 이어서 분석하거나, 답하지 않기로 할 때까지 남는다(ProjectSql.UNDECIDED).
alter table analysis
    -- 제안 없이 질문만 내고 끝났으면 1, 아니면 null이다. 분석을 끝낼 때 적는다. 화면이 5초마다 세므로, 쌓인 질문과 제안을 모두 훑지 않게 한다.
    add column asks_only    boolean,
    -- 사람이 답하지 않기로 한 때.
    add column dismissed_at datetime(6);

update analysis a set a.asks_only = true
 where a.status = 'SUCCEEDED'
   and exists (select 1 from analysis_question q where q.analysis_id = a.id)
   and not exists (select 1 from analysis_proposal p where p.analysis_id = a.id);

alter table analysis
    -- 답을 기다릴 수 있는 분석과, 같은 이슈의 뒤에 온 분석을 찾는다. 긴 글이 든 행을 읽지 않게 볼 값을 모두 넣는다.
    add key ix_analysis_asks_only (asks_only, dismissed_at, repo_key, issue_number, created_at, finished_at),
    add key ix_analysis_issue (repo_key, issue_number, created_at, status);
