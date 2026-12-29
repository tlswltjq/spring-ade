package com.ade.storage

import com.ade.domain.AttemptId
import com.ade.domain.FiledIssue
import com.ade.domain.FiledIssueStatus
import com.ade.domain.IssueDraft
import com.ade.domain.IssueOrigin
import com.ade.domain.IssuePublication
import com.ade.domain.IssueSource
import com.ade.domain.ProjectId
import com.ade.domain.TaskId
import com.ade.domain.UserId
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue

// Data Access 레이어. ADE가 등록하는 이슈의 저장소다. table filed_issue를 읽고 쓴다. 바꿀 때는 트랜잭션 안에서 lock으로 잠그고 읽은 값을 고쳐 update한다.
// 잠그는 차례는 작업, 프로젝트, 이슈다.
@Repository
class FiledIssueRepository(
    private val jdbcClient: JdbcClient,
    private val objectMapper: ObjectMapper,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun append(issue: FiledIssue) {
        val screen: IssueSource.Screen? = issue.source as? IssueSource.Screen
        val work: IssueSource.Work? = issue.source as? IssueSource.Work
        jdbcClient.sql(
            """
            insert into filed_issue (id, project_id, origin, depth, title, title_key, body, evidence, created_by, created_login, task_id, attempt_id, source_number,
                                     issue_number, issue_requested_at, issue_refusals, status, duplicate_of, reason, created_at, settled_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
        ).params(
            with(issue) {
                listOf(
                    id, projectId.value, origin.name, depth, draft.title, draft.titleKey, draft.body, objectMapper.writeValueAsString(draft.evidence), screen?.by?.value, screen?.login, work?.taskId?.value, work?.attemptId?.value, work?.number,
                    this.issue.number, this.issue.requestedAt?.toDateTime(), this.issue.refusals, status.name, duplicateOf, reason?.take(MAX_REASON_LENGTH), createdAt.toDateTime(), settledAt?.toDateTime(),
                )
            },
        ).update()
    }

    // 값이 테이블의 규칙에 맞지 않아 저장할 수 없으면 false다. DB에 닿지 않은 것과 lock은 그대로 던져, 부르는 쪽이 기다렸다 다시 하게 한다.
    fun appendIfValid(issue: FiledIssue): Boolean = try {
        append(issue)
        true
    } catch (e: DataAccessException) {
        if (e !is DataIntegrityViolationException && (e.cause as? SQLException)?.errorCode != CHECK_VIOLATED) throw e
        log.error("이슈로 등록할 것을 저장하지 못했다: {}", issue.id, e)
        false
    }

    // 등록이 어디까지 왔는지만 바뀐다. 글은 고치지 않는다.
    fun update(issue: FiledIssue) {
        jdbcClient.sql("update filed_issue set issue_number = ?, issue_requested_at = ?, issue_refusals = ?, status = ?, duplicate_of = ?, reason = ?, settled_at = ? where id = ?").params(
            with(issue) { listOf(this.issue.number, this.issue.requestedAt?.toDateTime(), this.issue.refusals, status.name, duplicateOf, reason?.take(MAX_REASON_LENGTH), settledAt?.toDateTime(), id) },
        ).update()
    }

    fun find(id: String): FiledIssue? = jdbcClient.sql("select * from filed_issue where id = ?").param(id).query { row, _ -> toIssue(row) }.optional().orElse(null)

    // 다른 트랜잭션이 끝나기를 기다려 잠그고 지금의 값을 읽는다. 부르는 쪽이 연 트랜잭션이 끝날 때까지 잠근다.
    fun lock(id: String): FiledIssue? = jdbcClient.sql("select * from filed_issue where id = ? for update").param(id).query { row, _ -> toIssue(row) }.optional().orElse(null)

    // 그 번호가 등록한 이슈면 그것.
    fun findByNumber(projectId: ProjectId, number: Int): FiledIssue? =
        jdbcClient.sql("select * from filed_issue where project_id = ? and issue_number = ?").params(projectId.value, number).query { row, _ -> toIssue(row) }.optional().orElse(null)

    // numbers 가운데 등록한 이슈의 번호.
    fun findNumbers(projectId: ProjectId, numbers: Collection<Int>): Set<Int> = if (numbers.isEmpty()) emptySet() else
        jdbcClient.sql("select issue_number from filed_issue where project_id = :project and issue_number in (:numbers)").param("project", projectId.value).param("numbers", numbers)
            .query { row, _ -> row.getInt("issue_number") }.set()

    // GitHub에 만들라고 했는데 아직 번호를 받지 못한 이슈가 있는지.
    fun isPublishing(projectId: ProjectId): Boolean =
        jdbcClient.sql("select exists (select 1 from filed_issue where project_id = ? and status = 'PENDING' and issue_requested_at is not null)").param(projectId.value).query(Boolean::class.java).single()

    // 아직 등록하지 않은 것. 오래된 것부터다.
    fun findPending(): List<FiledIssue> = jdbcClient.sql("select * from filed_issue where status = 'PENDING' order by created_at, id").query { row, _ -> toIssue(row) }.list()

    // 그 프로젝트에서 아직 등록하지 않은 것과, since 뒤에 거절된 것. 거절된 뒤에 제목이 같은 것을 새로 적었으면 뺀다. 새 것부터다.
    // 화면에서 적고 기다리던 사이에 같은 이슈가 생겨 등록하지 않은 것도 알려야 한다. 바로 안 것은 적은 자리에서 이미 알렸다. 뒤늦게 안 것에만 이유가 있다.
    fun findUnfiled(projectId: ProjectId, since: Instant, limit: Int): List<FiledIssue> = jdbcClient.sql(
        """
        select * from filed_issue f where f.project_id = ?
           and (f.status = 'PENDING' or ((f.status = 'REFUSED' or (f.status = 'DUPLICATE' and f.origin = 'SCREEN' and f.reason is not null)) and f.settled_at > ?
                and not exists (select 1 from filed_issue l where l.project_id = f.project_id and l.title_key = f.title_key and l.created_at > f.created_at)))
         order by f.created_at desc, f.id limit ?
        """,
    ).params(projectId.value, since.toDateTime(), limit).query { row, _ -> toIssue(row) }.list()

    // 그 작업에서 발견한 것. 발견한 차례다.
    fun findAll(taskId: TaskId): List<FiledIssue> = jdbcClient.sql("select * from filed_issue where task_id = ? order by created_at, id").param(taskId.value).query { row, _ -> toIssue(row) }.list()

    // 그 프로젝트에서 제목이 같은 다른 것. 오래된 것부터다.
    fun findSameTitle(issue: FiledIssue): List<FiledIssue> = jdbcClient.sql("select * from filed_issue where project_id = ? and id <> ? and title_key = ? order by created_at, id")
        .params(issue.projectId.value, issue.id, issue.draft.titleKey).query { row, _ -> toIssue(row) }.list()

    // 만들라고 했는지 알 수 없게 된 것을 모두 그렇게 적는다. 그러면 만들기 전에 GitHub에서 먼저 찾아 본다.
    fun doubtAll() {
        jdbcClient.sql("update filed_issue set issue_requested_at = created_at where status = 'PENDING' and issue_requested_at is null").update()
    }

    private fun toIssue(row: ResultSet) = FiledIssue(
        id = row.getString("id"),
        projectId = ProjectId(row.getString("project_id")),
        draft = IssueDraft(row.getString("title"), row.getString("body"), objectMapper.readValue<List<String>>(row.getString("evidence"))),
        source = when (IssueOrigin.valueOf(row.getString("origin"))) {
            IssueOrigin.SCREEN -> IssueSource.Screen(UserId(row.getString("created_by")), row.getString("created_login"))
            IssueOrigin.WORK -> IssueSource.Work(TaskId(row.getString("task_id")), AttemptId(row.getString("attempt_id")), row.getInt("source_number"))
        },
        depth = row.getInt("depth"),
        issue = IssuePublication(row.getObject("issue_number") as Int?, row.instant("issue_requested_at"), row.getInt("issue_refusals"), closedAt = null),
        status = FiledIssueStatus.valueOf(row.getString("status")),
        duplicateOf = row.getObject("duplicate_of") as Int?,
        reason = row.getString("reason"),
        createdAt = checkNotNull(row.instant("created_at")),
        settledAt = row.instant("settled_at"),
    )

    companion object {
        // column의 길이.
        private const val MAX_REASON_LENGTH = 500

        // MySQL이 check 제약에 걸렸을 때의 번호. Spring은 이것을 DataIntegrityViolationException으로 바꾸지 않는다.
        private const val CHECK_VIOLATED = 3819
    }
}
