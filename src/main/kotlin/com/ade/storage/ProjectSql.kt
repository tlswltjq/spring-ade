package com.ade.storage

import com.ade.domain.WorkspaceId

// 작업과 분석을 프로젝트로 거르는 조건. 꺼낼 때와 셀 때, 보여 줄 때가 같아야 한다.
object ProjectSql {
    // 일을 맡는 프로젝트의 id. domain의 ProjectStanding.isReady와 같아야 한다.
    const val READY_IDS = "select p.id from project p join github_repository r on r.id = p.repository_id join github_installation i on i.id = r.installation_id " +
        "where p.state = 'READY' and r.has_access and i.status = 'ACTIVE'"

    // 화면에 보일 기록만 남기는 조건. alias는 task나 analysis다. workspace가 없으면(ade.mode=local) 거르지 않는다. 있으면 parameter :workspace를 넣는다.
    // 프로젝트가 없는 기록은 옮기기 전의 것이라 보여 주되, 바꾸지는 못하게 한다(RecordAccess).
    fun visible(alias: String, workspace: WorkspaceId?): String =
        if (workspace == null) "true" else "($alias.project_id is null or $alias.project_id in (select id from project where workspace_id = :workspace))"

    // 사람이 할 일을 모을 때 남기는 조건. 보관한 프로젝트의 것과, 바꿀 수 없는 옛 기록(프로젝트가 없는 것)은 뺀다. parameter는 visible과 같다.
    fun active(alias: String, workspace: WorkspaceId?): String =
        if (workspace == null) "true" else "$alias.project_id in (select id from project where workspace_id = :workspace and state <> 'ARCHIVED')"

    // 분석 a와 같은 이슈의, a보다 나중에 맡긴 분석. 실패했거나 취소한 것은 a를 잇지 못했으므로 뺀다.
    // index를 정해 준다. MySQL은 다른 index(uq_analysis_active)를 골라 요약까지 든 긴 행을 읽는다.
    const val NEWER_ANALYSIS = "from analysis newer force index (ix_analysis_issue) where newer.repo_key = a.repo_key and newer.issue_number = a.issue_number " +
        "and newer.created_at > a.created_at and newer.status in ('QUEUED', 'RUNNING', 'SUCCEEDED')"

    // 분석 a가 끝난 뒤에 같은 이슈를 맡긴 작업.
    const val LATER_TASK = "from task later where later.repo_key = a.repo_key and later.issue_number = a.issue_number and later.created_at > coalesce(a.finished_at, a.created_at)"

    private const val FOLLOWED_UP = "(exists (select 1 $NEWER_ANALYSIS) or exists (select 1 $LATER_TASK))"

    // 제안 없이 질문만 낸 분석 a의 AnswerState. 그런 분석이 아니면 null이다. WAITING인 것은 UNDECIDED에 든다.
    const val ANSWER_STATE = "case when a.asks_only is null then null when $FOLLOWED_UP then 'FOLLOWED_UP' when a.dismissed_at is not null then 'DISMISSED' else 'WAITING' end"

    // 사람이 정할 것이 남은 분석의 id. 아직 정하지 않은 제안이 있거나, 제안 없이 질문만 냈는데 아무것도 이어지지 않았고 답하지 않기로 하지도 않은 것이다.
    // 답을 모두 적었어도 다시 분석하기 전에는 남는다. 두 가지는 겹치지 않는다.
    // union을 한 번 더 싼다. 그러지 않으면 MySQL이 바깥의 분석마다 이것을 다시 찾는다.
    const val UNDECIDED = "select analysis_id from (select analysis_id from analysis_proposal where decision is null " +
        "union all select a.id from analysis a where a.asks_only = true and a.dismissed_at is null and not $FOLLOWED_UP) undecided"
}
