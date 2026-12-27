package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.isDatabaseOutage
import org.springframework.stereotype.Component

// 분석과 그 제안을 읽는다.
@Component
class AnalysisReader(
    private val analysisRepository: AnalysisRepository,
    private val projectRepository: ProjectRepository,
    private val workReadinessReader: WorkReadinessReader,
) {
    fun read(id: AnalysisId): AnalysisRecord = analysisRepository.findRecord(id) ?: throw AnalysisNotFoundException()

    // 제안 없이 질문만 낸 분석이 지금 어떤지. 다른 분석이면 null이다.
    fun readAnswerStanding(id: AnalysisId): AnswerStanding? = analysisRepository.findAnswerStanding(id)

    // 분석의 목록 한 쪽. 새 것부터다. workspaceId가 없으면(ade.mode=local) 모두 읽는다. project는 filter.projectId의 프로젝트다. 볼 수 있는지는 부르는 쪽이 먼저 확인한다.
    fun readBoard(workspaceId: WorkspaceId?, filter: AnalysisFilter, project: Project?): AnalysisBoard {
        // 다음 쪽이 있는지 알려고 하나 더 읽는다.
        val entries: List<AnalysisEntry> = analysisRepository.findEntries(workspaceId, project?.id, filter.undecidedOnly, AnalysisBoard.PAGE_SIZE + 1, filter.page.toLong() * AnalysisBoard.PAGE_SIZE)
        val hasAny: Boolean = entries.isNotEmpty() || analysisRepository.exists(workspaceId, project?.id)
        // 화면이 5초마다 다시 읽으므로 맡길 수 있는지는 분석이 하나도 없을 때만 본다.
        val isUnused: Boolean = entries.isEmpty() && !filter.undecidedOnly && (filter.page == 0 || !hasAny)
        return AnalysisBoard(
            project, analysisRepository.countUndecided(workspaceId, project?.id), entries.take(AnalysisBoard.PAGE_SIZE), hasNext = entries.size > AnalysisBoard.PAGE_SIZE, hasAny,
            start = if (isUnused) readStart(workspaceId, project) else null,
        )
    }

    private fun readStart(workspaceId: WorkspaceId?, project: Project?): AnalysisStart {
        if (project != null) return AnalysisStart(workReadinessReader.read(project, AgentWork.ANALYSIS), listOf(project))
        val projects: List<Project>? = workspaceId?.let { projectRepository.findAll(it) }?.filter { it.state != ProjectState.ARCHIVED }
        return AnalysisStart(workReadinessReader.readForAnalysis(hasReadyProject = projects == null || projects.any { it.state == ProjectState.READY }), projects)
    }

    // 에이전트의 이름 순서로, 한 에이전트에서는 새 버전부터다.
    fun readSummaries(workspaceId: WorkspaceId?): List<AnalysisSummary> = analysisRepository.findSummaries(workspaceId)

    // 실행 중에 취소를 받았는지. DB에 닿지 않아 모르면 받지 않은 것으로 보고 하던 일을 한다. 끝을 저장할 때 다시 본다(AnalysisFinisher).
    fun isCancelRequested(id: AnalysisId): Boolean = try {
        analysisRepository.isCancelRequested(id)
    } catch (e: Exception) {
        rethrowIfInterrupted(e)
        if (!isDatabaseOutage(e)) throw e
        false
    }
}
