package com.ade.storage

import com.ade.domain.AttemptId
import com.ade.domain.Inquiry
import com.ade.domain.InquiryAnswer
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryId
import com.ade.domain.InquiryStatus
import com.ade.domain.InquirySubject
import com.ade.domain.InquirySubjectKind
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import com.ade.domain.TriageId
import com.ade.domain.WorkspaceId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

// Data Access 레이어. 사람에게 물은 것의 저장소다. table inquiry를 읽고 쓴다.
@Repository
class InquiryRepository(
    private val jdbcClient: JdbcClient,
    private val json: JsonMapper,
) {
    fun append(draft: InquiryDraft, askedAt: Instant): Inquiry {
        val key = GeneratedKeyHolder()
        jdbcClient.sql(
            """
            insert into inquiry (subject_kind, subject_id, attempt_id, repo, project_id, issue_number, decider, question, background, options, recommended, reason, told, status, asked_at)
            values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?)
            """,
        ).params(
            listOf(
                draft.subject.kind.name, draft.subject.id, draft.attemptId?.value, draft.repository.name, draft.repository.projectId?.value, draft.issueNumber, draft.decider,
                draft.content.question, draft.content.background, json.writeValueAsString(draft.content.options), draft.content.recommended, draft.content.reason,
                draft.told.ifEmpty { null }?.let { json.writeValueAsString(it) }, askedAt.toDateTime(),
            ),
        ).update(key)
        return checkNotNull(find(InquiryId(checkNotNull(key.key).toLong())))
    }

    fun find(id: InquiryId): Inquiry? = jdbcClient.sql("$SELECT where q.id = ?").param(id.value).query { row, _ -> toInquiry(row) }.optional().orElse(null)

    // 무엇이 물었는지는 바뀌지 않아 잠그지 않고 읽는다.
    fun findSubject(id: InquiryId): InquirySubject? = jdbcClient.sql("select subject_kind, subject_id from inquiry where id = ?").param(id.value)
        .query { row, _ -> toSubject(row) }.optional().orElse(null)

    // 다른 트랜잭션이 끝나기를 기다려 잠그고 지금의 값을 읽는다.
    fun lock(id: InquiryId): Inquiry? = jdbcClient.sql("$SELECT where q.id = ? for update").param(id.value).query { row, _ -> toInquiry(row) }.optional().orElse(null)

    // 그것이 물은 것 모두. 물은 차례다.
    fun findAll(subject: InquirySubject): List<Inquiry> =
        jdbcClient.sql("$SELECT where q.subject_kind = ? and q.subject_id = ? order by q.id").params(subject.kind.name, subject.id).query { row, _ -> toInquiry(row) }.list()

    // 그 이슈나 PR에 단 질문 모두. 물은 차례다.
    fun findAll(repository: RepositoryRef, issueNumber: Int): List<Inquiry> =
        jdbcClient.sql("$SELECT where q.repo_key = ? and q.issue_number = ? order by q.id").params(repository.key, issueNumber).query { row, _ -> toInquiry(row) }.list()

    // 답을 기다리는 것. 오래 기다린 것부터다. workspaceId가 없으면(ade.mode=local) 모두 읽는다.
    fun findOpen(workspaceId: WorkspaceId?): List<Inquiry> =
        jdbcClient.sql("$SELECT where q.status = 'OPEN' and ${ProjectSql.visible("q", workspaceId)} order by q.asked_at, q.id").param("workspace", workspaceId?.value)
            .query { row, _ -> toInquiry(row) }.list()

    // 이슈를 분류하다가 물은 것 가운데 답을 기다리는 것. projectId가 없으면 모든 프로젝트의 것이다.
    fun findOpenTriages(projectId: ProjectId? = null): List<Inquiry> =
        jdbcClient.sql("$SELECT where q.status = 'OPEN' and q.subject_kind = 'TRIAGE' and (:project is null or q.project_id = :project) order by q.id").param("project", projectId?.value)
            .query { row, _ -> toInquiry(row) }.list()

    // 그 작업이 지금 맡은 일(Task.fixNumber)을 하며 물은 수. 사람이 마지막으로 다시 맡긴 뒤의 것만 센다(TaskRepository.restartBudget).
    fun countAsked(taskId: TaskId): Int = jdbcClient.sql(
        "select count(*) from inquiry q join task_attempt a on a.id = q.attempt_id join task t on t.id = a.task_id " +
            "where t.id = ? and a.fix_number = t.fix_number and a.attempt_number > t.budget_after_attempt",
    ).param(taskId.value).query(Int::class.java).single()

    // 답하거나 거두는 트랜잭션 안에서 부른다. 다른 트랜잭션이 방금 닫은 것도 보게 잠그고 읽는다.
    // index를 정해 주지 않으면 MySQL이 status의 index를 골라 다른 작업의 열린 질문까지 잠그고, 함께 답하는 둘이 서로를 기다린다.
    fun lockOpen(subject: InquirySubject): List<InquiryId> =
        jdbcClient.sql("select id from inquiry force index (ix_inquiry_subject) where subject_kind = ? and subject_id = ? and status = 'OPEN' order by id for update").params(subject.kind.name, subject.id)
            .query(Long::class.java).list().filterNotNull().map { InquiryId(it) }

    // 잠그고 열려 있는 것을 확인한 뒤에 부른다.
    fun answer(id: InquiryId, answer: InquiryAnswer) {
        val updated: Int = jdbcClient.sql("update inquiry set status = 'ANSWERED', answer = ?, answered_option = ?, answered_by = ?, answer_url = ?, closed_at = ? where id = ? and status = 'OPEN'")
            .params(listOf(answer.text, answer.option, answer.by, answer.url, answer.answeredAt.toDateTime(), id.value)).update()
        check(updated == 1) { "열려 있지 않은 질문입니다: ${id.label}" }
    }

    // 그사이 답했거나 거뒀으면 고치지 않는다. 답한 사람이 본 것이 남아야 한다.
    fun refresh(id: InquiryId, content: InquiryContent) {
        jdbcClient.sql("update inquiry set background = ?, recommended = ?, reason = ? where id = ? and status = 'OPEN'").params(listOf(content.background, content.recommended, content.reason, id.value)).update()
    }

    fun withdraw(ids: List<InquiryId>, closedAt: Instant) {
        if (ids.isEmpty()) return
        jdbcClient.sql("update inquiry set status = 'WITHDRAWN', closed_at = :now where id in (:ids) and status = 'OPEN'").param("now", closedAt.toDateTime()).param("ids", ids.map { it.value }).update()
    }

    private fun toInquiry(row: ResultSet) = Inquiry(
        id = InquiryId(row.getLong("id")),
        subject = toSubject(row),
        attemptId = row.getString("attempt_id")?.let { AttemptId(it) },
        repository = RepositoryRef(row.getString("name"), row.getString("project_id")?.let { ProjectId(it) }),
        issueNumber = row.getInt("issue_number").takeUnless { row.wasNull() },
        content = InquiryContent.of(
            question = row.getString("question"),
            background = row.getString("background"),
            options = json.readValue(row.getString("options"), Array<String>::class.java).toList(),
            recommended = row.getInt("recommended").takeUnless { row.wasNull() },
            reason = row.getString("reason"),
        ),
        status = InquiryStatus.valueOf(row.getString("status")),
        answer = row.getString("answer")?.let { text ->
            InquiryAnswer(text, row.getInt("answered_option").takeUnless { row.wasNull() }, row.getString("answered_by"), checkNotNull(row.instant("closed_at")), row.getString("answer_url"))
        },
        askedAt = checkNotNull(row.instant("asked_at")),
        decider = row.getString("decider"),
        closedAt = row.instant("closed_at"),
        told = row.getString("told")?.let { json.readValue(it, Array<String>::class.java).toSet() }.orEmpty(),
    )

    private fun toSubject(row: ResultSet): InquirySubject = when (InquirySubjectKind.valueOf(row.getString("subject_kind"))) {
        InquirySubjectKind.TASK -> InquirySubject.OfTask(TaskId(row.getString("subject_id")))
        InquirySubjectKind.GOAL -> InquirySubject.Goal(row.getString("subject_id"))
        InquirySubjectKind.TRIAGE -> InquirySubject.Triage(TriageId(row.getString("subject_id")))
    }

    companion object {
        // 저장소의 이름은 물을 때의 것이 아니라 지금의 것이다. 잠글 때 다른 table까지 잠그지 않게 join하지 않는다.
        private const val SELECT =
            "select q.*, coalesce((select named.full_name from project owner join github_repository named on named.id = owner.repository_id where owner.id = q.project_id), q.repo) as name from inquiry q"
    }
}
