package com.ade.storage

import com.ade.domain.AutoMergeStatus
import com.ade.domain.Goal
import com.ade.domain.GoalFinding
import com.ade.domain.GoalId
import com.ade.domain.GoalInstruction
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalLimits
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalPullRequest
import com.ade.domain.GoalResults
import com.ade.domain.GoalRound
import com.ade.domain.GoalStatus
import com.ade.domain.IssuePublication
import com.ade.domain.ProjectId
import com.ade.domain.PullRequestState
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import com.ade.domain.UserId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue
import java.sql.ResultSet
import java.time.Instant

// Data Access 레이어. Goal과 그 바퀴, 나눈 이슈, 도중에 더한 지시의 저장소다. table goal, goal_round, goal_issue, goal_instruction을 읽고 쓴다.
// 바꿀 때는 트랜잭션 안에서 lock으로 Goal을 잠그고 읽은 값을 고쳐 update한다. 바퀴와 이슈도 그 Goal을 잠그고 고친다.
// 잠그는 차례는 작업, 프로젝트, Goal이다. Goal을 잠근 채로 작업을 잠그지 않는다.
@Repository
class GoalRepository(
    private val jdbcClient: JdbcClient,
    private val objectMapper: ObjectMapper,
) {
    fun append(goal: Goal) {
        jdbcClient.sql(
            """
            insert into goal (id, project_id, instruction, base_branch, status, round, round_limit, issue_limit, budget_usd, requirements,
                              issue_number, issue_requested_at, issue_refusals, issue_closed_at, issue_adopted, note, created_by, created_at, updated_at, ended_at, revising_since)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            with(goal) {
                listOf(
                    id.value, projectId.value, instruction, baseBranch, status.name, round, limits.rounds, limits.issues, limits.budgetUsd, toJson(requirements),
                    issue.number, issue.requestedAt?.toDateTime(), issue.refusals, issue.closedAt?.toDateTime(), isIssueAdopted, note, createdBy.value, createdAt.toDateTime(), updatedAt.toDateTime(), endedAt?.toDateTime(), revisingSince?.toDateTime(),
                )
            },
        ).update()
    }

    fun update(goal: Goal) {
        jdbcClient.sql(
            """
            update goal set base_branch = ?, status = ?, round = ?, round_limit = ?, issue_limit = ?, budget_usd = ?, requirements = ?,
                            issue_number = ?, issue_requested_at = ?, issue_refusals = ?, issue_closed_at = ?, note = ?, updated_at = ?, ended_at = ?, revising_since = ?
             where id = ?
            """,
        ).params(
            with(goal) {
                listOf(
                    baseBranch, status.name, round, limits.rounds, limits.issues, limits.budgetUsd, toJson(requirements),
                    issue.number, issue.requestedAt?.toDateTime(), issue.refusals, issue.closedAt?.toDateTime(), note?.take(MAX_NOTE_LENGTH), updatedAt.toDateTime(), endedAt?.toDateTime(), revisingSince?.toDateTime(), id.value,
                )
            },
        ).update()
    }

    fun find(id: GoalId): Goal? = jdbcClient.sql("select * from goal where id = ?").param(id.value).query { row, _ -> toGoal(row) }.optional().orElse(null)

    // 다른 트랜잭션이 끝나기를 기다려 잠그고 지금의 값을 읽는다. 부르는 쪽이 연 트랜잭션이 끝날 때까지 잠근다.
    fun lock(id: GoalId): Goal? = jdbcClient.sql("select * from goal where id = ? for update").param(id.value).query { row, _ -> toGoal(row) }.optional().orElse(null)

    // 끝나지 않은 것. 오래된 것부터다.
    fun findUnended(): List<Goal> = jdbcClient.sql("select * from goal where ended_at is null order by created_at, id").query { row, _ -> toGoal(row) }.list()

    // since 뒤에 끝났는데 GitHub에 닫지 않은 이슈나 멈추지 않은 작업이 남은 것. 끝난 뒤의 정리(GoalCleaner)가 본다. 멈춘 것의 나눈 이슈는 끝낸 것만 닫는다. 만들어졌는지 모르는 이슈도 찾아서 닫는다.
    fun findToClean(since: Instant): List<Goal> = jdbcClient.sql(
        """
        select * from goal g where g.ended_at > ?
           and ((not (g.issue_adopted and g.status = 'STOPPED') and (g.issue_number is not null or g.issue_requested_at is not null) and g.issue_closed_at is null)
                or exists (select 1 from goal_issue i where i.goal_id = g.id and (i.issue_number is not null or i.issue_requested_at is not null) and i.issue_closed_at is null and i.status <> 'OPEN')
                or exists (select 1 from task t where t.goal_id = g.id and t.status in ('QUEUED', 'RUNNING', 'ASKED')))
         order by g.ended_at
        """,
    ).param(since.toDateTime()).query { row, _ -> toGoal(row) }.list()

    // 그 Goal의 기다리거나 실행 중이거나 사람에게 묻고 있는 작업. 새 것부터라, 앞의 것을 취소해 뒤의 것이 시작되는 일이 없다.
    fun findActiveTasks(id: GoalId): List<TaskId> = jdbcClient.sql("select id from task where goal_id = ? and status in ('QUEUED', 'RUNNING', 'ASKED') order by created_at desc, id").param(id.value)
        .query { row, _ -> TaskId(row.getString("id")) }.list()

    // 그 프로젝트의 것. 새 것부터다.
    fun findAll(projectId: ProjectId, limit: Int): List<Goal> =
        jdbcClient.sql("select * from goal where project_id = ? order by created_at desc, id limit ?").params(projectId.value, limit).query { row, _ -> toGoal(row) }.list()

    // 그 번호가 Goal 자신의 이슈이면 그 Goal. 나눈 이슈는 findIssue로 찾는다. 사람이 쓴 이슈에서 시작한 Goal은 끝나거나 멈출 때까지만이다. 그 뒤에는 보통 이슈라, 작업을 맡기거나 새 Goal을 시작할 수 있다.
    fun findByIssue(projectId: ProjectId, issueNumber: Int): Goal? =
        jdbcClient.sql("select * from goal where project_id = ? and issue_number = ? and $OWNS_ISSUE").params(projectId.value, issueNumber).query { row, _ -> toGoal(row) }.optional().orElse(null)

    // 사람이 쓴 그 이슈에서 시작했다가 끝나거나 멈춘 Goal이 있는지.
    fun hasEndedOn(projectId: ProjectId, issueNumber: Int): Boolean =
        jdbcClient.sql("select exists (select 1 from goal where project_id = ? and issue_number = ? and issue_adopted and ended_at is not null)").params(projectId.value, issueNumber).query(Boolean::class.java).single()

    // 사람이 쓴 이슈에서 시작한 Goal이 끝난 뒤에, 사람이 그 이슈에 일을 새로 맡겼는지. 그 일이 멈췄어도 그렇다. 앞서 맡겼던 작업을 다시 시킨 것도 든다.
    fun isIssueReused(goal: Goal): Boolean = goal.isIssueAdopted && goal.endedAt != null && jdbcClient.sql(
        """
        select exists (select 1 from goal where project_id = :project and issue_number = :issue and id <> :id and created_at >= :ended)
            or exists (select 1 from task where project_id = :project and issue_number = :issue and kind = 'CHANGE' and updated_at >= :ended)
            or exists (select 1 from analysis where project_id = :project and issue_number = :issue and created_at >= :ended)
        """,
    ).param("project", goal.projectId.value).param("issue", goal.issue.number).param("id", goal.id.value).param("ended", goal.endedAt.toDateTime()).query(Boolean::class.java).single()

    // Goal 자신의 이슈인지. 프로젝트가 아니면(ade.mode=local) Goal이 없다.
    fun isGoal(repository: RepositoryRef, issueNumber: Int): Boolean = repository.projectId?.let { findByIssue(it, issueNumber) } != null

    fun appendRound(round: GoalRound) {
        jdbcClient.sql("insert into goal_round (goal_id, round, task_id, outcome, summary, findings, base_commit, created_at, planned_at, closed_at, retries) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").params(
            with(round) { listOf(goalId.value, number, taskId.value, outcome?.name, summary, toJson(findings), baseCommit, createdAt.toDateTime(), plannedAt?.toDateTime(), closedAt?.toDateTime(), retries) },
        ).update()
    }

    fun updateRound(round: GoalRound) {
        jdbcClient.sql("update goal_round set task_id = ?, outcome = ?, summary = ?, findings = ?, base_commit = ?, planned_at = ?, closed_at = ?, retries = ? where goal_id = ? and round = ?").params(
            with(round) { listOf(taskId.value, outcome?.name, summary, toJson(findings), baseCommit, plannedAt?.toDateTime(), closedAt?.toDateTime(), retries, goalId.value, number) },
        ).update()
    }

    // 바퀴의 순서다.
    fun findRounds(id: GoalId): List<GoalRound> = jdbcClient.sql("select * from goal_round where goal_id = ? order by round").param(id.value).query { row, _ -> toRound(row) }.list()

    // 그 작업(TaskKind.PLAN)이 정하는 바퀴.
    fun findRound(taskId: TaskId): GoalRound? = jdbcClient.sql("select * from goal_round where task_id = ?").param(taskId.value).query { row, _ -> toRound(row) }.optional().orElse(null)

    fun appendInstruction(instruction: GoalInstruction) {
        jdbcClient.sql("insert into goal_instruction (goal_id, number, text, added_by, created_at, round) values (?, ?, ?, ?, ?, ?)")
            .params(with(instruction) { listOf(goalId.value, number, text, by, createdAt.toDateTime(), round) }).update()
    }

    // 그 바퀴가 아직 보지 않은 지시를 모두 보고 나눴다.
    fun markInstructionsSeen(id: GoalId, round: Int) {
        jdbcClient.sql("update goal_instruction set round = ? where goal_id = ? and round is null").params(round, id.value).update()
    }

    // 더한 차례다.
    fun findInstructions(id: GoalId): List<GoalInstruction> = jdbcClient.sql("select * from goal_instruction where goal_id = ? order by number").param(id.value).query { row, _ ->
        GoalInstruction(GoalId(row.getString("goal_id")), row.getInt("number"), row.getString("text"), row.getString("added_by"), checkNotNull(row.instant("created_at")), row.getObject("round") as Int?)
    }.list()

    fun appendIssue(issue: GoalIssue) {
        jdbcClient.sql(
            """
            insert into goal_issue (id, goal_id, number, round, title, body, after_numbers, issue_number, issue_requested_at, issue_refusals, issue_closed_at, task_id, retries, status, reason, created_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            listOf(
                issue.id, issue.goalId.value, issue.number, issue.round, issue.title, issue.body, objectMapper.writeValueAsString(issue.after),
                issue.issue.number, issue.issue.requestedAt?.toDateTime(), issue.issue.refusals, issue.issue.closedAt?.toDateTime(), issue.taskId?.value, issue.retries, issue.status.name, issue.reason, issue.createdAt.toDateTime(),
            ),
        ).update()
    }

    fun updateIssue(issue: GoalIssue) {
        jdbcClient.sql("update goal_issue set round = ?, issue_number = ?, issue_requested_at = ?, issue_refusals = ?, issue_closed_at = ?, task_id = ?, retries = ?, status = ?, reason = ? where id = ?").params(
            listOf(
                issue.round, issue.issue.number, issue.issue.requestedAt?.toDateTime(), issue.issue.refusals, issue.issue.closedAt?.toDateTime(),
                issue.taskId?.value, issue.retries, issue.status.name, issue.reason?.take(MAX_REASON_LENGTH), issue.id,
            ),
        ).update()
    }

    // number의 순서다.
    fun findIssues(id: GoalId): List<GoalIssue> = jdbcClient.sql("select * from goal_issue where goal_id = ? order by number").param(id.value).query { row, _ -> toIssue(row) }.list()

    // 그 번호의 GitHub 이슈가 Goal을 나눈 것이면 그것.
    fun findIssue(projectId: ProjectId, issueNumber: Int): GoalIssue? = jdbcClient.sql(
        "select i.* from goal_issue i join goal g on g.id = i.goal_id where g.project_id = ? and i.issue_number = ?",
    ).params(projectId.value, issueNumber).query { row, _ -> toIssue(row) }.optional().orElse(null)

    // numbers 가운데 서버가 만든 이슈. 값은 Goal 자신의 이슈인지다. false면 나눈 이슈다.
    fun findCreated(projectId: ProjectId, numbers: Collection<Int>): Map<Int, Boolean> = if (numbers.isEmpty()) emptyMap() else jdbcClient.sql(
        """
        select issue_number, true as is_goal from goal where project_id = :project and issue_number in (:numbers) and $OWNS_ISSUE
        union all
        select i.issue_number, false from goal_issue i join goal g on g.id = i.goal_id where g.project_id = :project and i.issue_number in (:numbers)
        """,
    ).param("project", projectId.value).param("numbers", numbers).query { row, _ -> row.getInt("issue_number") to row.getBoolean("is_goal") }.list().toMap()

    // GitHub에 이슈를 만들라고 했는데 아직 번호를 받지 못한 Goal이 있는지. 끝난 것은 endedSince 뒤에 끝난 것만 본다.
    fun isPublishing(projectId: ProjectId, endedSince: Instant): Boolean = jdbcClient.sql(
        """
        select exists (select 1 from goal g where g.project_id = :project and (g.ended_at is null or g.ended_at >= :endedSince)
                          and ((g.issue_number is null and g.issue_requested_at is not null)
                               or exists (select 1 from goal_issue i where i.goal_id = g.id and i.issue_number is null and i.issue_requested_at is not null)))
        """,
    ).param("project", projectId.value).param("endedSince", endedSince.toDateTime()).query(Boolean::class.java).single()

    // Goal의 작업에서 센다. 사람이 나눈 이슈에 다시 맡긴 것도 든다.
    fun countResults(id: GoalId): GoalResults = jdbcClient.sql(
        """
        select (select count(*) from goal_issue where goal_id = :id and issue_number is not null) as issues,
               (select count(*) from task t join pull_request p on p.task_id = t.id where t.goal_id = :id and p.state = 'MERGED') as merged,
               (select count(*) from task t join auto_merge a on a.task_id = t.id where t.goal_id = :id and a.status = 'MERGED') as by_server,
               (select count(*) from inquiry q where q.subject_kind = 'GOAL' and q.subject_id = :id and q.status = 'ANSWERED')
                   + (select count(*) from task t join inquiry q on q.subject_kind = 'TASK' and q.subject_id = t.id where t.goal_id = :id and q.status = 'ANSWERED') as answers,
               (select count(*) from task t join task_fix f on f.task_id = t.id where t.goal_id = :id and f.kind = 'REVIEW') as requests,
               (select count(*) from task t join task_attempt a on a.task_id = t.id where t.goal_id = :id and a.status not in ('RUNNING', 'SUCCEEDED')) as failed
        """,
    ).param("id", id.value).query { row, _ -> GoalResults(row.getInt("issues"), row.getInt("merged"), row.getInt("by_server"), row.getInt("answers"), row.getInt("requests"), row.getInt("failed")) }.single()

    // Goal의 작업이 연 PR. 번호의 차례다. countResults와 같은 작업을 센다.
    fun findPullRequests(id: GoalId): List<GoalPullRequest> = jdbcClient.sql(
        """
        select p.pr_number, p.state, a.status as merge_status
          from task t join pull_request p on p.task_id = t.id left join auto_merge a on a.task_id = t.id
         where t.goal_id = ? order by p.pr_number
        """,
    ).param(id.value).query { row, _ -> GoalPullRequest(row.getInt("pr_number"), PullRequestState.valueOf(row.getString("state")), row.getString("merge_status")?.let { AutoMergeStatus.valueOf(it) }) }.list()

    private fun toJson(value: List<*>): String? = value.ifEmpty { null }?.let { objectMapper.writeValueAsString(it) }

    private inline fun <reified T> fromJson(value: String?): List<T> = value?.let { objectMapper.readValue<List<T>>(it) }.orEmpty()

    private fun toPublication(row: ResultSet) = IssuePublication(
        number = row.getObject("issue_number") as Int?,
        requestedAt = row.instant("issue_requested_at"),
        refusals = row.getInt("issue_refusals"),
        closedAt = row.instant("issue_closed_at"),
    )

    private fun toGoal(row: ResultSet) = Goal(
        id = GoalId(row.getString("id")),
        projectId = ProjectId(row.getString("project_id")),
        instruction = row.getString("instruction"),
        baseBranch = row.getString("base_branch"),
        status = GoalStatus.valueOf(row.getString("status")),
        round = row.getInt("round"),
        limits = GoalLimits(row.getInt("round_limit"), row.getInt("issue_limit"), row.getBigDecimal("budget_usd")),
        requirements = fromJson(row.getString("requirements")),
        issue = toPublication(row),
        note = row.getString("note"),
        createdBy = UserId(row.getString("created_by")),
        createdAt = checkNotNull(row.instant("created_at")),
        updatedAt = checkNotNull(row.instant("updated_at")),
        endedAt = row.instant("ended_at"),
        revisingSince = row.instant("revising_since"),
        isIssueAdopted = row.getBoolean("issue_adopted"),
    )

    private fun toRound(row: ResultSet) = GoalRound(
        goalId = GoalId(row.getString("goal_id")),
        number = row.getInt("round"),
        taskId = TaskId(row.getString("task_id")),
        outcome = row.getString("outcome")?.let { GoalOutcome.valueOf(it) },
        summary = row.getString("summary"),
        findings = fromJson<GoalFinding>(row.getString("findings")),
        baseCommit = row.getString("base_commit"),
        createdAt = checkNotNull(row.instant("created_at")),
        plannedAt = row.instant("planned_at"),
        closedAt = row.instant("closed_at"),
        retries = row.getInt("retries"),
    )

    private fun toIssue(row: ResultSet) = GoalIssue(
        id = row.getString("id"),
        goalId = GoalId(row.getString("goal_id")),
        number = row.getInt("number"),
        round = row.getInt("round"),
        title = row.getString("title"),
        body = row.getString("body"),
        after = fromJson(row.getString("after_numbers")),
        issue = toPublication(row),
        taskId = row.getString("task_id")?.let { TaskId(it) },
        retries = row.getInt("retries"),
        status = GoalIssueStatus.valueOf(row.getString("status")),
        reason = row.getString("reason"),
        createdAt = checkNotNull(row.instant("created_at")),
    )

    companion object {
        // column의 길이.
        private const val MAX_NOTE_LENGTH = 500
        private const val MAX_REASON_LENGTH = 1000

        // 그 GitHub 이슈가 지금 Goal의 것인지.
        private const val OWNS_ISSUE = "not (issue_adopted and ended_at is not null)"
    }
}
