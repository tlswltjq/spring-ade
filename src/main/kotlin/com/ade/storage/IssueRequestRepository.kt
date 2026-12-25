package com.ade.storage

import com.ade.domain.AnalysisId
import com.ade.domain.IssueWatch
import com.ade.domain.TaskId
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 이슈의 댓글로 맡긴 것(issue_request)과 저장소마다 어디까지 읽었는지(issue_watch)를 읽고 쓴다.
@Repository
class IssueRequestRepository(
    private val jdbcClient: JdbcClient,
) {
    // 아직 본 적이 없는 저장소면 null이다.
    fun findWatch(repo: String): IssueWatch? = jdbcClient.sql("select started_at, read_until from issue_watch where repo = ?").param(repo)
        .query { row, _ -> IssueWatch(checkNotNull(row.instant("started_at")), checkNotNull(row.instant("read_until"))) }.optional().orElse(null)

    fun startWatch(repo: String, startedAt: Instant) {
        jdbcClient.sql("insert into issue_watch (repo, started_at, read_until) values (?, ?, ?)").params(repo, startedAt.toDateTime(), startedAt.toDateTime()).update()
    }

    fun markRead(repo: String, readUntil: Instant) {
        jdbcClient.sql("update issue_watch set read_until = ? where repo = ?").params(readUntil.toDateTime(), repo).update()
    }

    // 작업을 맡겼으면 taskId, 분석을 맡겼으면 analysisId가 있다. 맡지 못했으면 둘 다 없다.
    fun append(commentUrl: String, createdAt: Instant, taskId: TaskId? = null, analysisId: AnalysisId? = null) {
        jdbcClient.sql("insert into issue_request (comment_url, task_id, analysis_id, created_at) values (:url, :task, :analysis, :createdAt)")
            .param("url", commentUrl).param("task", taskId?.value).param("analysis", analysisId?.value).param("createdAt", createdAt.toDateTime()).update()
    }

    fun exists(commentUrl: String): Boolean =
        jdbcClient.sql("select count(*) from issue_request where comment_url = ?").param(commentUrl).query(Int::class.java).single() > 0

    // 댓글로 맡긴 작업인지. 작업을 끝내는 트랜잭션이 먼저 시작했어도 그사이 저장한 것이 보이게 잠그며 읽는다.
    fun exists(taskId: TaskId): Boolean =
        jdbcClient.sql("select comment_url from issue_request where task_id = ? limit 1 for share").param(taskId.value).query(String::class.java).optional().isPresent

    // 댓글로 맡긴 분석인지. 위와 같이 잠그며 읽는다.
    fun exists(analysisId: AnalysisId): Boolean =
        jdbcClient.sql("select comment_url from issue_request where analysis_id = ? limit 1 for share").param(analysisId.value).query(String::class.java).optional().isPresent
}
