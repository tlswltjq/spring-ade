package com.ade.storage

import com.ade.domain.AnalysisStatus
import com.ade.domain.AnswerState
import com.ade.domain.OverlapKind
import com.ade.domain.PullRequestState
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskKind
import com.ade.domain.TaskStatus
import com.ade.domain.WorkOverlap
import java.sql.ResultSet
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 이슈마다 새 작업과 겹칠 수 있는 작업과 분석을 찾는다. 접수하는 트랜잭션에서도 부르므로, 그 뒤에 잠그고 다시 읽을 작업을 미리 읽어 두지 않게 entity로 읽지 않는다.
@Repository
class WorkOverlapRepository(
    private val jdbcClient: JdbcClient,
) {
    // 먼저 맡긴 것부터다. 작업이 앞이고 분석이 뒤다.
    fun findAll(repository: RepositoryRef, issueNumbers: List<Int>): List<WorkOverlap> =
        if (issueNumbers.isEmpty()) emptyList() else findTasks(repository, issueNumbers) + findAnalyses(repository, issueNumbers)

    private fun findTasks(repository: RepositoryRef, issueNumbers: List<Int>): List<WorkOverlap> = jdbcClient.sql(
        """
        select t.id, t.issue_number, t.scope, t.status, p.pr_number, p.state
          from task t left join pull_request p on p.task_id = t.id
         where t.repo_key = :repository and t.issue_number in (:issues) and t.kind <> :plan
           and (t.status not in (:ended) or p.state in (:states))
         order by t.created_at, t.id
        """,
    ).param("repository", repository.key).param("issues", issueNumbers).param("plan", TaskKind.PLAN.name)
        .param("ended", TaskStatus.entries.filter { it.isEnded }.map { it.name }).param("states", listOf(PullRequestState.OPEN.name, PullRequestState.MERGED.name))
        .query { row, _ -> toTask(row) }.list()

    private fun toTask(row: ResultSet): WorkOverlap {
        val kind: OverlapKind = when (row.getString("state")) {
            PullRequestState.OPEN.name -> OverlapKind.PULL_REQUEST
            PullRequestState.MERGED.name -> OverlapKind.MERGED
            else -> OverlapKind.TASK
        }
        return WorkOverlap(
            row.getString("id"), row.getInt("issue_number"), kind, setOf(row.getString("scope").ifEmpty { null }),
            pullRequestNumber = if (kind == OverlapKind.TASK) null else row.getInt("pr_number"),
            isActive = !TaskStatus.valueOf(row.getString("status")).isEnded,
        )
    }

    // 분석은 이슈 전체를 본다. 제안을 냈으면 아직 정하지 않은 제안의 범위만 본다. 제안 없이 질문만 낸 것은 아직 답을 기다릴 때만이다.
    private fun findAnalyses(repository: RepositoryRef, issueNumbers: List<Int>): List<WorkOverlap> = jdbcClient.sql(
        """
        select a.id, a.issue_number, a.status, p.scope, p.analysis_id
          from analysis a left join analysis_proposal p on p.analysis_id = a.id and p.decision is null
         where a.repo_key = :repository and a.issue_number in (:issues) and (a.status in (:running) or p.analysis_id is not null or ${ProjectSql.ANSWER_STATE} = :waiting)
         order by a.created_at, a.id
        """,
    ).param("repository", repository.key).param("issues", issueNumbers).param("running", RUNNING).param("waiting", AnswerState.WAITING.name)
        .query { row, _ ->
            val kind: OverlapKind = when {
                row.getString("status") in RUNNING -> OverlapKind.ANALYSIS
                row.getString("analysis_id") != null -> OverlapKind.PROPOSALS
                else -> OverlapKind.QUESTIONS
            }
            WorkOverlap(row.getString("id"), row.getInt("issue_number"), kind, setOf(row.getString("scope")), pullRequestNumber = null, isActive = false)
        }.list()
        .groupBy { it.id }.values.map { rows -> rows.first().let { WorkOverlap(it.id, it.issueNumber, it.kind, rows.flatMap { row -> row.scopes }.toSet(), pullRequestNumber = null, isActive = false) } }

    companion object {
        private val RUNNING: List<String> = listOf(AnalysisStatus.QUEUED.name, AnalysisStatus.RUNNING.name)
    }
}
