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

    // 아직 정하지 않은 제안이 있는 분석의 id.
    const val UNDECIDED = "select analysis_id from analysis_proposal where decision is null"
}
