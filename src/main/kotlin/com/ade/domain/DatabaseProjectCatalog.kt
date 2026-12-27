package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import org.springframework.stereotype.Component

// DB에 등록한 프로젝트. 부를 때마다 DB에서 읽어, 서버를 켠 채로 등록하거나 고친 것이 바로 보인다.
@Component
@ConditionalOnAppMode
class DatabaseProjectCatalog(
    private val projectRepository: ProjectRepository,
) : ProjectCatalog {
    // 활성화한 적이 없는 프로젝트는 따를 설정이 없어 들지 않는다.
    override fun findAll(): List<TargetRepository> = withSettings(projectRepository.findAll())

    override fun findReady(): List<TargetRepository> = withSettings(projectRepository.findReady())

    // 이름만으로는 어느 프로젝트인지 알 수 없다. 이름은 바뀌고 다른 저장소가 다시 쓴다.
    override fun getReady(repository: RepositoryRef): TargetRepository {
        val project: Project? = repository.projectId?.takeIf { projectRepository.findStanding(it)?.isReady == true }?.let { projectRepository.find(it) }
        return project?.let { withSettings(listOf(it)) }?.singleOrNull() ?: throw RepositoryNotAllowedException()
    }

    override fun findFor(task: Task): TargetRepository? = findPinned(task.projectId, task.revisionId)

    override fun findFor(analysis: Analysis): TargetRepository? = findPinned(analysis.projectId, analysis.revisionId)

    // 서버의 기본 image는 프로젝트가 하나도 없어도 들지 않는다. 기본 환경에는 지울 것이 없다.
    override fun findRuntimes(): Set<AgentRuntime> = projectRepository.findRuntimesInUse().toSet()

    // 프로젝트의 설정은 서버가 떠 있어야 고칠 수 있다. image가 없으면 그것을 쓰는 일만 준비하다 실패한다.
    override fun findRequiredImages(): Set<String> = emptySet()

    // 접수할 때의 설정이지만 이름은 지금의 것이다. 옮겨 온 끝난 기록에는 설정 버전이 없어, 다시 맡기면 지금의 설정을 따른다.
    private fun findPinned(projectId: ProjectId?, revisionId: RevisionId?): TargetRepository? {
        val project: Project = projectId?.let { projectRepository.find(it) } ?: return null
        if (project.state == ProjectState.BLOCKED || project.state == ProjectState.ARCHIVED) return null
        return (revisionId ?: project.activeRevisionId)?.let { projectRepository.findRevision(it) }?.let { toTarget(project, it) }
    }

    private fun withSettings(projects: List<Project>): List<TargetRepository> {
        val revisions: Map<RevisionId, ProjectRevision> = projectRepository.findRevisions(projects.mapNotNull { it.activeRevisionId }).associateBy { it.id }
        return projects.mapNotNull { project -> project.activeRevisionId?.let { revisions[it] }?.let { toTarget(project, it) } }
    }

    private fun toTarget(project: Project, revision: ProjectRevision): TargetRepository = with(revision) {
        TargetRepository(project.repository.name, settings.baseBranch, runtime, settings.checks, project.id, id, settings.agent, settings.analyst)
    }
}
