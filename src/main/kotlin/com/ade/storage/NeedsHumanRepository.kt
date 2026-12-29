package com.ade.storage

import com.ade.domain.InquiryId
import com.ade.domain.NeedsHumanLabel
import com.ade.domain.ProjectId
import com.ade.domain.TriageId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 사람을 기다리는 이슈와 PR을 찾고, needs-human 라벨을 붙인 기록을 table needs_human_label에 저장한다.
@Repository
class NeedsHumanRepository(
    private val jdbcClient: JdbcClient,
) {
    // GitHub에 단 열린 질문. 댓글을 아직 달지 못한 것과, 그사이 PR이 끝난 것은 뺀다. 질문과 그 댓글은 같은 때에 적는다(InquiryDesk).
    fun findQuestions(projectId: ProjectId): List<InquiryId> = jdbcClient.sql(
        """
        select q.id from inquiry q
         where q.project_id = ? and q.status = 'OPEN' and q.issue_number is not null
           and exists (select 1 from reply r where r.issue_number = q.issue_number and r.created_at = q.asked_at and r.sent_at is not null)
           and not exists (select 1 from pull_request p where q.subject_kind = 'TASK' and p.task_id = q.subject_id and p.state <> 'OPEN')
         order by q.id
        """,
    ).param(projectId.value).query { row, _ -> InquiryId(row.getLong(1)) }.list()

    // 이슈를 분류하다가 물었지만 before까지 댓글을 달지 못한 질문의 이슈 번호와 분류.
    fun findUnpostedTriages(projectId: ProjectId, before: Instant): Map<Int, TriageId> = jdbcClient.sql(
        """
        select q.issue_number, q.subject_id from inquiry q
         where q.project_id = ? and q.status = 'OPEN' and q.subject_kind = 'TRIAGE' and q.asked_at < ?
           and exists (select 1 from reply r where r.issue_number = q.issue_number and r.created_at = q.asked_at and r.sent_at is null)
        """,
    ).params(projectId.value, before.toDateTime()).query { row, _ -> row.getInt(1) to TriageId(row.getString(2)) }.list().toMap()

    // 자동 병합이 사람에게 넘긴 열린 PR의 번호와 그 commit. TurnSql의 HELD와 같은 조건이다.
    fun findHeld(projectId: ProjectId): Map<Int, String> = jdbcClient.sql(
        """
        select p.pr_number, progress.head_commit from auto_merge progress
          join task t on t.id = progress.task_id
          join pull_request p on p.task_id = t.id
          join project_auto_merge rule on rule.project_id = t.project_id
         where t.project_id = ? and progress.status = 'HELD' and p.state = 'OPEN'
           and if(t.kind = 'REVIEW', rule.outside <> 'OFF', rule.enabled and t.status = 'PR_OPENED')
        """,
    ).param(projectId.value).query { row, _ -> row.getInt(1) to row.getString(2) }.list().toMap()

    fun findLabels(projectId: ProjectId): List<NeedsHumanLabel> =
        jdbcClient.sql("select * from needs_human_label where project_id = ? order by issue_number").param(projectId.value)
            .query { row, _ ->
                NeedsHumanLabel(
                    row.getInt("issue_number"), row.getString("cause"), row.getInt("reattached"), row.getBoolean("dismissed"),
                    row.getBoolean("by_person"), row.instant("read_until"), row.instant("closed_at"),
                )
            }.list()

    // 라벨이 붙어 있어야 하는지. 떼어져 있으면 사람이 답한 것일 수 있다.
    fun isExpected(projectId: ProjectId, number: Int): Boolean =
        jdbcClient.sql("select exists (select 1 from needs_human_label where project_id = ? and issue_number = ? and not dismissed)").params(projectId.value, number).query(Boolean::class.java).single()

    fun save(projectId: ProjectId, label: NeedsHumanLabel, now: Instant) {
        jdbcClient.sql(
            """
            insert into needs_human_label (project_id, issue_number, cause, reattached, dismissed, by_person, read_until, closed_at, updated_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?) as new
            on duplicate key update cause = new.cause, reattached = new.reattached, dismissed = new.dismissed, by_person = new.by_person,
                                    read_until = new.read_until, closed_at = new.closed_at, updated_at = new.updated_at
            """,
        ).params(with(label) { listOf(projectId.value, number, cause, reattached, isDismissed, isByPerson, readUntil?.toDateTime(), closedAt?.toDateTime(), now.toDateTime()) }).update()
    }

    fun delete(projectId: ProjectId, number: Int) {
        jdbcClient.sql("delete from needs_human_label where project_id = ? and issue_number = ?").params(projectId.value, number).update()
    }
}
