package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectAuditRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람이 정한 설정을 새 버전으로 저장한다. 활성화한 설정은 바꾸지 않는다. 확인하고 활성화해야 새 일이 따른다.
@Component
@ConditionalOnAppMode
class ProjectSettingsWriter(
    private val projectRepository: ProjectRepository,
    private val auditRepository: ProjectAuditRepository,
    private val setupProfiles: SetupProfiles,
    private val agentReader: AgentReader,
    private val projectSnapshots: ProjectSnapshots,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    fun write(viewer: Viewer, project: Project, settings: ProjectSettings, expectedVersion: Int): ProjectRevision {
        requireWritable(project, expectedVersion)
        requireValid(settings)
        val runtime: AgentRuntime = setupProfiles.find(settings.setupProfile) ?: throw SettingsRejectedException("고른 실행 환경이 서버에 없습니다. 서버의 설정(ade.setup-profiles)에 적은 것과 서버에 들어 있는 것만 고를 수 있습니다.")
        val repository = TargetRepository(project.repository.name, settings.baseBranch, runtime, settings.checks, project.id)
        // 등록하지 않았거나 그 일을 맡지 않는 에이전트면 예외다. 적지 않았으면 서버의 기본 에이전트가 맡는다. 없어도 저장은 한다.
        settings.agent?.let { agentReader.resolveName(repository, it) }
        settings.analyst?.let { agentReader.readForAnalysis(it) }
        // 기준 branch가 있는지 본다.
        projectSnapshots.take(repository)
        return checkNotNull(transactionTemplate.execute { append(viewer, project.id, settings, runtime, expectedVersion) })
    }

    // 기준 branch를 받아 보는 사이에 다른 화면에서 저장했을 수 있어 잠그고 다시 본다.
    private fun append(viewer: Viewer, projectId: ProjectId, settings: ProjectSettings, runtime: AgentRuntime, expectedVersion: Int): ProjectRevision {
        requireWritable(projectRepository.lock(projectId) ?: throw ProjectNotFoundException(), expectedVersion)
        val number: Int = (projectRepository.findLatestRevision(projectId)?.number ?: 0) + 1
        val id = RevisionId("rev_" + UUID.randomUUID().toString().replace("-", ""))
        val revision = ProjectRevision(id, projectId, number, settings, runtime, viewer.userId, Instant.now(clock))
        projectRepository.append(revision)
        projectRepository.touch(projectId)
        auditRepository.append("SAVE_SETTINGS", "설정 ${id.value}, ${number}번째", revision.createdAt, viewer.userId, projectId)
        return revision
    }

    // 첫 설정을 확인하는 동안에는 고치지 않는다. 고치려면 확인을 취소한다.
    private fun requireWritable(project: Project, expectedVersion: Int) {
        if (project.version != expectedVersion) throw ProjectChangedException()
        if (project.state !in WRITABLE) throw ProjectStateException(project.state)
    }

    // 폴더의 모양은 Check가 본다.
    private fun requireValid(settings: ProjectSettings) {
        fun reject(reason: String): Nothing = throw SettingsRejectedException(reason)
        // git이 다르게 읽는 글자를 막는다. 예를 들어 "*"면 모든 branch를 받는다.
        if (settings.baseBranch.length > MAX_BRANCH_LENGTH || !BRANCH.matches(settings.baseBranch)) reject("기준 branch의 이름이 올바르지 않습니다.")
        if (settings.checks.isEmpty()) reject("검증 명령을 하나 이상 적어 주세요.")
        if (settings.checks.size > MAX_CHECKS || settings.checks.any { it.paths.size > MAX_PATHS || it.dependsOn.size > MAX_PATHS }) {
            reject("검증은 ${MAX_CHECKS}개까지, 검증 하나의 폴더는 ${MAX_PATHS}개까지 적을 수 있습니다.")
        }
        if (settings.checks.any { it.command.length > MAX_COMMAND_LENGTH }) reject("검증 명령 하나는 ${MAX_COMMAND_LENGTH}자까지 적을 수 있습니다.")
        if (settings.checks.any { it.timeLimit < MIN_TIME_LIMIT || it.timeLimit > MAX_TIME_LIMIT }) reject("검증의 시간 상한은 1초부터 ${MAX_TIME_LIMIT.toHours()}시간까지 적을 수 있습니다.")
    }

    companion object {
        private val WRITABLE: Set<ProjectState> = setOf(ProjectState.DRAFT, ProjectState.READY, ProjectState.PAUSED)
        private const val MAX_BRANCH_LENGTH = 200
        private const val MAX_CHECKS = 20
        private const val MAX_PATHS = 50
        private const val MAX_COMMAND_LENGTH = 4000
        private val MIN_TIME_LIMIT: Duration = Duration.ofSeconds(1)
        private val MAX_TIME_LIMIT: Duration = Duration.ofHours(2)

        // git check-ref-format의 규칙 가운데 필요한 것. 마디는 "."이나 "-"로 시작하지 않고 ".lock"이나 "."으로 끝나지 않는다.
        private val BRANCH = Regex("""(?!.*(\.\.|@\{|\.lock(/|$)|\.(/|$)))[^\s\p{Cntrl}~^:?*\[\\/.-][^\s\p{Cntrl}~^:?*\[\\/]*(/[^\s\p{Cntrl}~^:?*\[\\/.-][^\s\p{Cntrl}~^:?*\[\\/]*)*""")
    }
}
