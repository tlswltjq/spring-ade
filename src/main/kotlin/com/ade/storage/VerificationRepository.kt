package com.ade.storage

import com.ade.ConditionalOnAppMode
import com.ade.domain.AgentRuntime
import com.ade.domain.CheckProgress
import com.ade.domain.ProjectId
import com.ade.domain.ProjectVerification
import com.ade.domain.RevisionId
import com.ade.domain.UserId
import com.ade.domain.VerificationId
import com.ade.domain.VerificationStatus
import java.sql.ResultSet
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

// Data Access 레이어. 프로젝트의 설정을 확인한 것의 저장소다. table project_verification을 읽고 쓰고, 실행 중이면 check_progress를 함께 읽는다.
@Repository
@ConditionalOnAppMode
class VerificationRepository(
    private val jdbcClient: JdbcClient,
    private val projectRepository: ProjectRepository,
) {
    fun append(verification: ProjectVerification) {
        jdbcClient.sql("insert into project_verification (id, revision_id, status, activate_by, created_at) values (?, ?, ?, ?, ?)")
            .params(listOf(verification.id.value, verification.revisionId.value, verification.status.name, verification.activateBy?.value, verification.createdAt.toDateTime())).update()
    }

    // 통과하면 일을 맡기 시작하게 한다.
    fun setActivateBy(id: VerificationId, by: UserId) {
        jdbcClient.sql("update project_verification set activate_by = ? where id = ?").params(by.value, id.value).update()
    }

    // 그 프로젝트의 것이 아니면 null이다.
    fun find(projectId: ProjectId, id: VerificationId): ProjectVerification? =
        jdbcClient.sql("$SELECT where v.id = ? and r.project_id = ?").params(id.value, projectId.value).query { row, _ -> toVerification(row) }.optional().orElse(null)

    // 그 설정을 마지막으로 확인한 것.
    fun findLatest(revisionId: RevisionId): ProjectVerification? =
        jdbcClient.sql("$SELECT where v.revision_id = ? order by v.created_at desc, v.id desc limit 1").param(revisionId.value).query { row, _ -> toVerification(row) }.optional().orElse(null)

    // 그 프로젝트의 아직 끝나지 않은 것. 새 설정의 확인을 맡기면 전의 것을 끝내므로 보통 하나다.
    fun findActive(projectId: ProjectId): List<ProjectVerification> =
        jdbcClient.sql("$SELECT where r.project_id = ? and v.active = 1 order by v.created_at").param(projectId.value).query { row, _ -> toVerification(row) }.list()

    // 가장 오래 기다린 것.
    fun findNext(): ProjectVerification? =
        jdbcClient.sql("$SELECT where v.status = 'QUEUED' order by v.created_at, v.id limit 1").query { row, _ -> toVerification(row) }.optional().orElse(null)

    fun findRunning(): List<ProjectVerification> = jdbcClient.sql("$SELECT where v.status = 'RUNNING'").query { row, _ -> toVerification(row) }.list()

    // 끝나지 않은 확인이 쓰는 실행 환경. 지우면 안 된다(DockerEnvironments).
    fun findActiveRuntimes(): Set<AgentRuntime> =
        projectRepository.findRevisions(jdbcClient.sql("select revision_id from project_verification where active = 1").query { row, _ -> RevisionId(row.getString("revision_id")) }.list())
            .map { it.runtime }.toSet()

    // 그사이 취소했으면 false다.
    fun start(id: VerificationId, at: Instant): Boolean =
        jdbcClient.sql("update project_verification set status = 'RUNNING', started_at = ? where id = ? and status = 'QUEUED'").params(at.toDateTime(), id.value).update() == 1

    // 이미 끝났으면 그대로 두고 false다. 취소한 뒤에 늦게 온 결과가 덮어쓰지 못한다.
    fun end(id: VerificationId, status: VerificationStatus, reason: String?, at: Instant, baseCommit: String? = null, imageDigest: String? = null): Boolean =
        jdbcClient.sql("update project_verification set status = ?, reason = ?, base_commit = ?, image_digest = ?, ended_at = ? where id = ? and status in ('QUEUED', 'RUNNING')")
            .params(listOf(status.name, reason, baseCommit, imageDigest?.take(MAX_DIGEST), at.toDateTime(), id.value)).update() == 1

    private fun toVerification(row: ResultSet) = ProjectVerification(
        id = VerificationId(row.getString("id")),
        revisionId = RevisionId(row.getString("revision_id")),
        status = VerificationStatus.valueOf(row.getString("status")),
        baseCommit = row.getString("base_commit"),
        imageDigest = row.getString("image_digest"),
        reason = row.getString("reason"),
        createdAt = checkNotNull(row.instant("created_at")),
        startedAt = row.instant("started_at"),
        endedAt = row.instant("ended_at"),
        activateBy = row.getString("activate_by")?.let { UserId(it) },
        progress = row.instant("check_started_at")?.let { CheckProgress(row.getInt("check_number"), row.getInt("check_total"), row.getString("check_directory"), it) },
    )

    companion object {
        private const val SELECT = "select v.*, p.number check_number, p.total check_total, p.directory check_directory, p.started_at check_started_at " +
            "from project_verification v join project_revision r on r.id = v.revision_id left join check_progress p on p.owner_id = v.id and v.status = 'RUNNING'"
        private const val MAX_DIGEST = 200
    }
}
