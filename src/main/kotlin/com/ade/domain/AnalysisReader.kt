package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.isDatabaseOutage
import org.springframework.stereotype.Component

// 분석과 그 제안을 읽는다.
@Component
class AnalysisReader(
    private val analysisRepository: AnalysisRepository,
) {
    fun read(id: AnalysisId): AnalysisRecord = analysisRepository.findRecord(id) ?: throw AnalysisNotFoundException()

    // 제안 없이 질문만 낸 분석이 지금 어떤지. 다른 분석이면 null이다.
    fun readAnswerStanding(id: AnalysisId): AnswerStanding? = analysisRepository.findAnswerStanding(id)

    // 분석의 목록 한 쪽. 새 것부터다. workspaceId가 없으면(ade.mode=local) 모두 읽는다.
    fun readBoard(workspaceId: WorkspaceId?, filter: AnalysisFilter): AnalysisBoard {
        // 다음 쪽이 있는지 알려고 하나 더 읽는다.
        val entries: List<AnalysisEntry> = analysisRepository.findEntries(workspaceId, filter.undecidedOnly, AnalysisBoard.PAGE_SIZE + 1, filter.page.toLong() * AnalysisBoard.PAGE_SIZE)
        return AnalysisBoard(analysisRepository.countUndecided(workspaceId), entries.take(AnalysisBoard.PAGE_SIZE), hasNext = entries.size > AnalysisBoard.PAGE_SIZE)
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
