package com.ade.application

import com.ade.domain.AgentReader
import com.ade.domain.AnalysisDetail
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisReader
import com.ade.domain.AnalysisRecord
import com.ade.domain.RecordAccess
import com.ade.domain.Viewer
import com.ade.domain.WaitReader
import com.ade.domain.WorkOverlap
import com.ade.domain.WorkOverlaps
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

// 기능: 분석과 그 제안, 기다리는 이유 조회.
@Service
class GetAnalysis(
    private val recordAccess: RecordAccess,
    private val analysisReader: AnalysisReader,
    private val waitReader: WaitReader,
    private val agentReader: AgentReader,
    private val workOverlaps: WorkOverlaps,
) {
    @Transactional(readOnly = true)
    fun execute(id: AnalysisId, viewer: Viewer? = null): AnalysisDetail {
        recordAccess.requireVisible(viewer, id)
        val record: AnalysisRecord = analysisReader.read(id)
        val others: List<WorkOverlap> = if (record.proposals.any { it.decision == null }) workOverlaps.findOpen(record) else emptyList()
        return AnalysisDetail(record, waitReader.find(record.analysis), agentReader.defaultFor(record.analysis), analysisReader.readAnswerStanding(id), others)
    }
}
