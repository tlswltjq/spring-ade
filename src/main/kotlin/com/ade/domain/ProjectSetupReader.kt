package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import com.ade.storage.VerificationRepository
import org.springframework.stereotype.Component

// 프로젝트의 설정 화면에 필요한 것을 모아 읽는다.
@Component
@ConditionalOnAppMode
class ProjectSetupReader(
    private val projectRepository: ProjectRepository,
    private val verificationRepository: VerificationRepository,
    private val setupProfiles: SetupProfiles,
    private val agentReader: AgentReader,
) {
    fun read(project: Project): ProjectSetup {
        val latest: ProjectRevision? = projectRepository.findLatestRevision(project.id)
        val agents: List<AgentProfile> = agentReader.readAll().map { it.profile }
        return ProjectSetup(
            project = project,
            active = project.activeRevisionId?.let { id -> latest?.takeIf { it.id == id } ?: projectRepository.findRevision(id) },
            latest = latest,
            verification = latest?.let { verificationRepository.findLatest(it.id) },
            profiles = setupProfiles.all,
            defaultRuntime = setupProfiles.default,
            taskAgents = agents.filter { it.takes(AgentWork.TASK) }.map { it.name },
            analysisAgents = agents.filter { it.takes(AgentWork.ANALYSIS) }.map { it.name },
            reviewAgents = agents.filter { it.executor.work == AgentWork.TASK }.map { it.name },
        )
    }

    fun readVerification(project: Project, id: VerificationId): ProjectVerification = verificationRepository.find(project.id, id) ?: throw VerificationNotFoundException()
}
