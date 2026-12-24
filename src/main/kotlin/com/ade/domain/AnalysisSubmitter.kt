package com.ade.domain

import com.ade.storage.AnalysisRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component

// 분석을 접수한다. 같은 이슈의 분석이 진행 중이면 새로 만들지 않고 그것을 돌려준다. 그 분석의 에이전트가 다르면 DifferentAnalysisAgentException이다.
@Component
class AnalysisSubmitter(
    private val analysisRepository: AnalysisRepository,
    private val clock: Clock,
) {
    // 트랜잭션을 열지 않는다. 저장이 유일 제약으로 실패한 뒤에 진행 중인 분석을 새로 읽어야 한다(TaskSubmitter와 같다).
    fun submit(repository: TargetRepository, issueNumber: Int, agentName: String): AnalysisSubmission {
        // 겹쳤는데 읽을 때는 없을 수 있다(그 사이에 끝났다). 그때는 한 번 더 넣어 본다.
        repeat(2) {
            val analysis = Analysis(
                id = AnalysisId("ana_" + UUID.randomUUID().toString().replace("-", "")),
                repo = repository.name,
                issueNumber = issueNumber,
                agentName = agentName,
                status = AnalysisStatus.QUEUED,
                cancelRequested = false,
                createdAt = Instant.now(clock),
            )
            try {
                analysisRepository.append(analysis)
                return AnalysisSubmission(analysis, created = true)
            } catch (e: ActiveAnalysisExistsException) {
                val active: Analysis? = analysisRepository.findActive(repository.name, issueNumber)
                if (active != null) {
                    if (active.agentName != agentName) throw DifferentAnalysisAgentException()
                    return AnalysisSubmission(active, created = false)
                }
            }
        }
        // 두 번 모두 겹치고 두 번 모두 그 분석이 바로 끝난 경우다. 다시 요청하면 된다.
        throw ActiveAnalysisExistsException()
    }
}
