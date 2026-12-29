package com.ade.storage

import com.ade.domain.ApprovedText
import com.ade.domain.AssignmentId
import com.ade.domain.IssueAssignment
import com.ade.domain.MergeGrade
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. `ade` 라벨로 맡긴 이슈를 저장한다. table issue_assignment를 읽고 쓴다.
@Repository
class IssueAssignmentRepository(
    private val jdbcClient: JdbcClient,
) {
    fun append(assignment: IssueAssignment) = with(assignment) {
        jdbcClient.sql(
            """
            insert into issue_assignment (id, project_id, repo, issue_number, labeled_at, labeled_by, grade, approved_title, approved_body, task_id, refusal, created_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            listOf(
                id.value, checkNotNull(repository.projectId).value, repository.name, issueNumber, labeledAt.toDateTime(), labeledBy, grade?.name, approved?.title, approved?.body, taskId?.value, refusal, createdAt.toDateTime(),
            ),
        ).update()
        Unit
    }

    // 이슈마다 마지막 라벨로 맡긴 것.
    fun findLatest(projectId: ProjectId, numbers: Collection<Int>): Map<Int, IssueAssignment> = if (numbers.isEmpty()) emptyMap() else jdbcClient.sql(
        """
        select a.* from issue_assignment a
         where a.project_id = :project and a.issue_number in (:numbers)
           and a.labeled_at = (select max(b.labeled_at) from issue_assignment b where b.project_id = a.project_id and b.issue_number = a.issue_number)
        """,
    ).param("project", projectId.value).param("numbers", numbers).query { row, _ -> toAssignment(row) }.list().associateBy { it.issueNumber }

    // 이슈마다 라벨로 마지막에 시작한 작업. 그 뒤에 붙인 라벨을 거절했어도 나온다.
    fun findLatestTasks(projectId: ProjectId, numbers: Collection<Int>): Map<Int, TaskId> = if (numbers.isEmpty()) emptyMap() else jdbcClient.sql(
        "select issue_number, task_id from issue_assignment where project_id = :project and issue_number in (:numbers) and task_id is not null order by labeled_at",
    ).param("project", projectId.value).param("numbers", numbers).query { row, _ -> row.getInt("issue_number") to TaskId(row.getString("task_id")) }.list().toMap()

    // `ade` 라벨로 맡긴 이슈의 번호. 최근에 등록한 이슈부터.
    fun findRecentNumbers(projectId: ProjectId, limit: Int): List<Int> =
        jdbcClient.sql("select distinct issue_number from issue_assignment where project_id = ? order by issue_number desc limit ?").params(projectId.value, limit).query { row, _ -> row.getInt(1) }.list()

    // 이 작업을 시작하게 한 라벨. 여러 번 붙였으면 마지막 것이다. 라벨로 시작한 작업이 아니면 null이다.
    fun findByTask(id: TaskId): IssueAssignment? = jdbcClient.sql(
        "select * from issue_assignment where task_id = ? order by labeled_at desc limit 1",
    ).param(id.value).query { row, _ -> toAssignment(row) }.optional().orElse(null)

    // 라벨로 시작한 작업인지. 작업을 끝내는 트랜잭션이 먼저 시작했어도 그사이 저장한 것이 보이게 잠그며 읽는다.
    fun exists(taskId: TaskId): Boolean =
        jdbcClient.sql("select id from issue_assignment where task_id = ? limit 1 for share").param(taskId.value).query(String::class.java).optional().isPresent

    // 작업마다 승인받은 이슈의 제목. 승인받은 글이 없는 작업은 나오지 않는다.
    fun findApprovedTitles(ids: Collection<TaskId>): Map<TaskId, String> = if (ids.isEmpty()) emptyMap() else jdbcClient.sql(
        "select task_id, approved_title from issue_assignment where task_id in (:ids) and approved_title is not null order by labeled_at",
    ).param("ids", ids.map { it.value }).query { row, _ -> TaskId(row.getString("task_id")) to row.getString("approved_title") }.list().toMap()

    // 이 라벨로 시작한 작업이 자원이나 자리를 기다리고 있는지. PR을 고치려고 기다리는 것은 세지 않는다.
    fun hasQueued(projectId: ProjectId): Boolean = jdbcClient.sql(
        "select exists (select 1 from issue_assignment a join task t on t.id = a.task_id where a.project_id = ? and t.status = 'QUEUED' and t.fix_number = 0)",
    ).param(projectId.value).query(Boolean::class.java).single()

    // 라벨에 묶여 진행 중이고 아직 PR을 열지 않은 작업. 작업마다 마지막 라벨 하나다. 이슈 자동 처리를 끄거나 멈춘 프로젝트의 것도 찾는다.
    fun findHeld(): List<IssueAssignment> = jdbcClient.sql(
        """
        select a.* from issue_assignment a join task t on t.id = a.task_id join project p on p.id = a.project_id
         where a.released_at is null and t.fix_number = 0 and t.status in ('QUEUED', 'RUNNING', 'ASKED') and p.state not in ('BLOCKED', 'ARCHIVED')
         order by a.labeled_at
        """,
    ).query { row, _ -> toAssignment(row) }.list().associateBy { it.taskId }.values.toList()

    // 작업을 라벨에서 푼다. 그 뒤로는 라벨을 떼도 취소하지 않고, 라벨로 승인한 등급도 쓰지 않는다. 라벨로 시작한 작업이 아니면 아무것도 하지 않는다.
    fun release(id: TaskId, now: Instant) {
        jdbcClient.sql("update issue_assignment set released_at = ? where task_id = ? and released_at is null").params(now.toDateTime(), id.value).update()
    }

    private fun toAssignment(row: ResultSet) = IssueAssignment(
        id = AssignmentId(row.getString("id")),
        repository = RepositoryRef(row.getString("repo"), ProjectId(row.getString("project_id"))),
        issueNumber = row.getInt("issue_number"),
        labeledAt = checkNotNull(row.instant("labeled_at")),
        labeledBy = row.getString("labeled_by"),
        grade = row.getString("grade")?.let { MergeGrade.valueOf(it) },
        approved = row.getString("approved_title")?.let { ApprovedText(it, row.getString("approved_body")) },
        taskId = row.getString("task_id")?.let { TaskId(it) },
        refusal = row.getString("refusal"),
        isReleased = row.getTimestamp("released_at") != null,
        createdAt = checkNotNull(row.instant("created_at")),
    )
}
