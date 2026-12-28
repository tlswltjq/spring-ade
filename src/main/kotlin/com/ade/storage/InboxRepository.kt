package com.ade.storage

import com.ade.domain.DefaultAgents
import com.ade.domain.InboxCounts
import com.ade.domain.InquiryId
import com.ade.domain.ProjectId
import com.ade.domain.ProjectStop
import com.ade.domain.StoppedProject
import com.ade.domain.TaskId
import com.ade.domain.Turn
import com.ade.domain.WorkspaceId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 사람을 기다리는 것을 세고 찾는다. 작업은 누구 차례인지(TurnSql)로 거르고, 셀 때와 찾을 때 같은 조건을 쓴다. 찾는 것은 모두 오래 기다린 것부터다.
// workspace가 없으면(ade.mode=local) 거르지 않고, 있으면 그 작업 공간에서 보관하지 않은 프로젝트의 것만이다. 프로젝트로 옮기지 않은 기록은 바꿀 수 없어 넣지 않는다.
@Repository
class InboxRepository(
    private val jdbcClient: JdbcClient,
    defaults: DefaultAgents,
) {
    private val defaultAgent = TurnSql.DefaultAgent(defaults)

    // 프로젝트마다의 수. 한 번에 세므로 모두 더하면 언제나 전체와 같다. 프로젝트가 없는 서버면 키가 null 하나다.
    fun count(workspace: WorkspaceId?): Map<ProjectId?, InboxCounts> = jdbcClient.sql(
        """
        with ${TurnSql.STUCK}, ${turns(workspace)}
        select project_id, kind, count(*) as size
          from (select project_id, turn as kind from turns
                 union all select q.project_id, '$QUESTION' from ${inquiries(workspace)}
                 union all select a.project_id, '$UNDECIDED' from ${analyses(workspace)}
                 union all select id, '$PROJECT' from ${projects(workspace)}) counted
         group by project_id, kind
        """,
    ).params(defaultAgent.params).param("workspace", workspace?.value)
        .query { row, _ -> Triple(row.getString("project_id")?.let { ProjectId(it) }, row.getString("kind"), row.getInt("size")) }.list()
        .groupBy({ it.first }, { it.second to it.third }).mapValues { (_, found) ->
            val sizes: Map<String, Int> = found.toMap()
            InboxCounts(sizes[QUESTION] ?: 0, sizes[UNDECIDED] ?: 0, sizes[PROJECT] ?: 0, Turn.entries.associateWith { sizes[it.name] ?: 0 }.filterValues { it > 0 })
        }

    fun findInquiries(workspace: WorkspaceId?, limit: Int): List<InquiryId> =
        jdbcClient.sql("with ${TurnSql.STUCK}, ${turns(workspace)} select q.id from ${inquiries(workspace)} order by q.asked_at, q.id limit :limit").params(defaultAgent.params).param("workspace", workspace?.value).param("limit", limit)
            .query(Long::class.java).list().filterNotNull().map { InquiryId(it) }

    fun findTasks(workspace: WorkspaceId?, turns: List<Turn>, limit: Int, newestFirst: Boolean = false): List<TaskId> =
        jdbcClient.sql("with ${TurnSql.STUCK}, ${turns(workspace)} select id from turns where turn in (:turns) order by since ${if (newestFirst) "desc" else ""}, id limit :limit")
            .params(defaultAgent.params).param("workspace", workspace?.value).param("turns", turns.map { it.name }).param("limit", limit).query(String::class.java).list().filterNotNull().map { TaskId(it) }

    fun findStoppedProjects(workspace: WorkspaceId?, limit: Int): List<StoppedProject> =
        jdbcClient.sql("select * from ${projects(workspace)} order by stopped.since, stopped.id limit :limit").param("workspace", workspace?.value).param("limit", limit).query { row, _ ->
            StoppedProject(ProjectId(row.getString("id")), ProjectStop.valueOf(row.getString("stop")), row.getString("reason"), checkNotNull(row.instant("since")))
        }.list()

    private fun turns(workspace: WorkspaceId?): String = TurnSql.turnsOf(local = workspace == null, defaultAgent, ProjectSql.active("t", workspace))

    // 작업이 물은 것은 그 답을 기다릴 때만이다. 그사이 PR이 끝났으면 답하지 않아도 된다. 물은 작업(turns)이 앞에 있어야 한다.
    private fun inquiries(workspace: WorkspaceId?): String =
        "inquiry q where q.status = 'OPEN' and ${ProjectSql.active("q", workspace)} and (q.subject_kind <> 'TASK' or q.subject_id in (select id from turns where turn = '${Turn.ANSWER}'))"

    private fun analyses(workspace: WorkspaceId?): String = "analysis a where a.id in (${ProjectSql.UNDECIDED}) and ${ProjectSql.active("a", workspace)}"

    // 막은 때와 자동 병합을 멈춘 때는 마지막으로 그렇게 한 기록에서 찾는다. 규칙의 updated_at은 멈춘 뒤에 사람이 규칙을 저장해도 바뀐다. 이유의 뒤에는 되돌리는 PR이 더해진다(MergeWatcher).
    private fun projects(workspace: WorkspaceId?): String =
        """
        (select b.id, 'BLOCKED' as stop, b.blocked_reason as reason,
                coalesce((select max(done.created_at) from project_audit done where done.project_id = b.id and done.action = 'BLOCK'), b.created_at) as since
           from project b where b.state = 'BLOCKED' and ${owned("b", workspace)}
         union all
         select h.id, 'AUTO_MERGE_HALTED', rule.halted_reason,
                coalesce((select max(done.created_at) from project_audit done where done.project_id = h.id and done.action = 'AUTO_MERGE_HALTED' and rule.halted_reason like concat(done.detail, '%')), rule.updated_at)
           from project h join project_auto_merge rule on rule.project_id = h.id where rule.halted_reason is not null and h.state <> 'ARCHIVED' and ${owned("h", workspace)}) stopped
        """

    // 프로젝트는 app에만 있다.
    private fun owned(alias: String, workspace: WorkspaceId?): String = if (workspace == null) "false" else "$alias.workspace_id = :workspace"

    companion object {
        // Turn의 이름과 겹치지 않아야 한다.
        private const val QUESTION = "QUESTION"
        private const val UNDECIDED = "UNDECIDED"
        private const val PROJECT = "PROJECT"
    }
}
