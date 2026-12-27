package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.MigrationRepository
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 설정 파일로 쓰던 때의 기록을 프로젝트로 옮긴다. 기록은 저장소의 이름만 알아, 어느 프로젝트의 것인지는 사람이 적은 연결(MigrationMapping)로만 정한다.
// 남의 프로젝트를 적었으면 ProjectNotFoundException이다.
@Component
@ConditionalOnAppMode
class RecordMigrator(
    private val projectAccess: ProjectAccess,
    private val projectRepository: ProjectRepository,
    private val migrationRepository: MigrationRepository,
    private val auditRepository: ProjectAuditRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 아무것도 바꾸지 않는다.
    fun preview(viewer: Viewer, mappings: List<MigrationMapping>): MigrationPreview {
        val mapped: Set<String> = mappings.map { it.oldName }.toSet()
        return MigrationPreview(inspect(viewer, mappings), migrationRepository.findNames().filter { it !in mapped }.map { migrationRepository.readRecords(it) })
    }

    // 모두 옮기거나 하나도 옮기지 않는다. 이미 옮긴 것은 건드리지 않아 여러 번 불러도 된다.
    // 실행 중인 일이 있으면 MigrationRunningException, 그 밖에 옮길 수 없으면 MigrationConflictException이다.
    fun apply(viewer: Viewer, mappings: List<MigrationMapping>): List<MigrationResult> {
        // 잠그기 전에 확인한다. 남의 프로젝트는 잠그지도 않는다.
        mappings.forEach { projectAccess.get(viewer, it.projectId) }
        return checkNotNull(
            transactionTemplate.execute {
                // 옮기는 동안 그 프로젝트에 새 일이 들어오거나 상태가 바뀌지 않는다. 여럿을 잠글 때 서로 기다리지 않게 늘 같은 차례로 잠근다.
                mappings.map { it.projectId.value }.distinct().sorted().forEach { projectRepository.lock(ProjectId(it)) }
                migrationRepository.lockActive(mappings.map { it.oldName })
                val problems: Set<MigrationProblem> = inspect(viewer, mappings).flatMap { it.problems }.toSet()
                if (MigrationProblem.RUNNING in problems) throw MigrationRunningException()
                if (problems.isNotEmpty()) throw MigrationConflictException()
                moveWatches(mappings)
                mappings.map { move(viewer, it) }
            },
        )
    }

    private fun inspect(viewer: Viewer, mappings: List<MigrationMapping>): List<MappingPreview> {
        val overlapping: Set<ProjectId> = mappings.groupBy({ it.projectId }, { it.oldName }).filter { (id, names) -> migrationRepository.hasOverlap(id, names.distinct()) }.keys
        return mappings.map { mapping ->
            val project: Project = projectAccess.get(viewer, mapping.projectId)
            val records: OldRecords = migrationRepository.readRecords(mapping.oldName)
            val baseBranch: String? = project.activeRevisionId?.let { projectRepository.findRevision(it) }?.settings?.baseBranch
            MappingPreview(
                mapping,
                records,
                problems = setOfNotNull(
                    MigrationProblem.RUNNING.takeIf { records.isRunning },
                    MigrationProblem.DUPLICATE_NAME.takeIf { mappings.count { it.oldName == mapping.oldName } > 1 },
                    MigrationProblem.PROJECT_NOT_ACTIVE.takeIf { projectRepository.findStanding(project.id)?.isWritable != true || baseBranch == null },
                    MigrationProblem.ACTIVE_OVERLAP.takeIf { project.id in overlapping },
                ),
                notices = setOfNotNull(
                    MigrationNotice.RENAMED.takeIf { project.repository.name != mapping.oldName },
                    MigrationNotice.BASE_BRANCH_CHANGED.takeIf { baseBranch != null && migrationRepository.hasOtherBaseBranch(mapping.oldName, baseBranch) },
                    MigrationNotice.WATCH_KEPT.takeIf { records.watched && migrationRepository.wasStopped(project.id) },
                ),
            )
        }
    }

    // 댓글을 읽던 곳에서 이어 읽는다. 서버를 바꾸는 사이에 쓴 댓글을 놓치지 않고, 이미 한 댓글은 옮긴 기록으로 가린다.
    private fun moveWatches(mappings: List<MigrationMapping>) = mappings.groupBy({ it.projectId }, { it.oldName }).forEach { (id, names) ->
        // 이름이 바뀌었던 저장소면 이름마다 하나씩 있다. 마지막 이름의 것이 맞다.
        val last: IssueWatch? = names.mapNotNull { migrationRepository.findWatch(it) }.maxByOrNull { it.readUntil }
        if (last != null && !migrationRepository.hasMovedWatch(id) && !migrationRepository.wasStopped(id)) migrationRepository.moveWatch(id, last)
        names.forEach { migrationRepository.markWatchMoved(it, id) }
    }

    private fun move(viewer: Viewer, mapping: MigrationMapping): MigrationResult {
        val project: Project = projectAccess.get(viewer, mapping.projectId)
        val result: MigrationResult = migrationRepository.move(mapping, checkNotNull(project.activeRevisionId))
        if (result.tasks > 0 || result.analyses > 0) {
            auditRepository.append("MIGRATE", "${mapping.oldName}의 작업 ${result.tasks}개와 분석 ${result.analyses}개를 옮겼다", Instant.now(clock), viewer.userId, project.id)
        }
        return result
    }
}
