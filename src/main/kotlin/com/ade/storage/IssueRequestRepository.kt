package com.ade.storage

import com.ade.domain.AnalysisId
import com.ade.domain.IssueWatch
import com.ade.domain.ProjectId
import com.ade.domain.Remark
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskId
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 이슈의 댓글로 맡긴 것(issue_request)과 저장소마다 어디까지 읽었는지(issue_watch)를 읽고 쓴다.
@Repository
class IssueRequestRepository(
    private val jdbcClient: JdbcClient,
) {
    // 아직 본 적이 없는 저장소면 null이다. 프로젝트는 활성화할 때 자기 행에 적는다(ProjectRepository).
    fun findWatch(repository: RepositoryRef): IssueWatch? = if (repository.projectId == null) findWatch(repository.name) else findWatch(repository.projectId)

    private fun findWatch(projectId: ProjectId): IssueWatch? = jdbcClient.sql("select watch_from as started_at, read_until from project where id = ? and watch_from is not null")
        .param(projectId.value).query { row, _ -> toWatch(row) }.optional().orElse(null)

    private fun findWatch(repo: String): IssueWatch? = jdbcClient.sql("select started_at, read_until from issue_watch where repo = ?").param(repo)
        .query { row, _ -> toWatch(row) }.optional().orElse(null)

    private fun toWatch(row: ResultSet): IssueWatch {
        val startedAt: Instant = checkNotNull(row.instant("started_at"))
        return IssueWatch(startedAt, row.instant("read_until") ?: startedAt)
    }

    // 설정 파일에 적은 저장소만이다.
    fun startWatch(repo: String, startedAt: Instant) {
        jdbcClient.sql("insert into issue_watch (repo, started_at, read_until) values (?, ?, ?)").params(repo, startedAt.toDateTime(), startedAt.toDateTime()).update()
    }

    fun markRead(repository: RepositoryRef, watch: IssueWatch, readUntil: Instant) {
        if (repository.projectId == null) markRead(repository.name, readUntil) else markRead(repository.projectId, watch, readUntil)
    }

    // 읽는 동안 다시 시작했거나 옛 기록을 옮겼으면(RecordMigrator) 읽을 곳이 바뀐 것이라 그대로 둔다.
    private fun markRead(projectId: ProjectId, watch: IssueWatch, readUntil: Instant) {
        jdbcClient.sql("update project set read_until = :until where id = :id and watch_from = :from and coalesce(read_until, watch_from) = :seen")
            .param("from", watch.startedAt.toDateTime()).param("seen", watch.readUntil.toDateTime()).param("until", readUntil.toDateTime()).param("id", projectId.value).update()
    }

    private fun markRead(repo: String, readUntil: Instant) {
        jdbcClient.sql("update issue_watch set read_until = ? where repo = ?").params(readUntil.toDateTime(), repo).update()
    }

    // 작업을 맡겼으면 taskId, 분석을 맡겼으면 analysisId가 있다. 맡지 못했거나 질문에 답한 것이면 둘 다 없다.
    fun append(repository: RepositoryRef, commentUrl: String, createdAt: Instant, taskId: TaskId? = null, analysisId: AnalysisId? = null) {
        jdbcClient.sql("insert into issue_request (comment_url, project_id, task_id, analysis_id, created_at) values (:url, :project, :task, :analysis, :createdAt)")
            .param("url", commentUrl).param("project", repository.projectId?.value).param("task", taskId?.value).param("analysis", analysisId?.value).param("createdAt", createdAt.toDateTime()).update()
    }

    // 프로젝트면 저장소의 이름이 바뀐 뒤에도 같은 댓글을 알아본다. 아직 프로젝트로 옮기지 않은 옛 이름의 기록도 본다. 이름이 여럿이라 하나씩 옮기는 사이에 이미 한 댓글을 다시 하지 않는다.
    // 댓글의 번호는 GitHub 전체에서 하나뿐이라 다른 저장소의 것과 섞이지 않는다.
    fun exists(repository: RepositoryRef, commentUrl: String): Boolean = if (repository.projectId == null) exists(commentUrl) else exists(repository.projectId, commentUrl)

    private fun exists(projectId: ProjectId, commentUrl: String): Boolean =
        jdbcClient.sql("select count(*) from issue_request where (project_id = ? or project_id is null) and comment_key = ?").params(projectId.value, Remark.keyOf(commentUrl)).query(Int::class.java).single() > 0

    private fun exists(commentUrl: String): Boolean =
        jdbcClient.sql("select count(*) from issue_request where comment_url = ?").param(commentUrl).query(Int::class.java).single() > 0

    // 댓글로 맡긴 작업인지. 작업을 끝내는 트랜잭션이 먼저 시작했어도 그사이 저장한 것이 보이게 잠그며 읽는다.
    fun exists(taskId: TaskId): Boolean =
        jdbcClient.sql("select comment_url from issue_request where task_id = ? limit 1 for share").param(taskId.value).query(String::class.java).optional().isPresent

    // 댓글로 맡긴 분석인지. 위와 같이 잠그며 읽는다.
    fun exists(analysisId: AnalysisId): Boolean =
        jdbcClient.sql("select comment_url from issue_request where analysis_id = ? limit 1 for share").param(analysisId.value).query(String::class.java).optional().isPresent
}
