package com.ade.domain

import com.ade.storage.AnalysisRepository
import com.ade.storage.GoalRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 분석을 접수한다. 같은 이슈의 분석이 진행 중이면 새로 만들지 않고 그것을 돌려준다. 그 분석의 에이전트가 다르면 DifferentAnalysisAgentException이다. Goal 자신의 이슈면 GoalIssueException이다.
@Component
class AnalysisSubmitter(
    private val analysisRepository: AnalysisRepository,
    private val goalRepository: GoalRepository,
    private val projectGate: ProjectGate,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // 다른 접수를 기다린 뒤에는 그것이 저장한 것이 보여야 한다(TaskSubmitter와 같다).
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // after는 분석의 저장과 한 트랜잭션에서 그 뒤에 할 일이다. 여기서 예외가 나면 분석도 저장하지 않는다. 진행 중이던 분석을 돌려줄 때도 부른다.
    // 전체를 한 트랜잭션으로 묶지 않는다. 저장이 유일 제약으로 실패한 뒤에 진행 중인 분석을 새로 읽어야 한다(TaskSubmitter와 같다).
    fun submit(repository: TargetRepository, issueNumber: Int, agentName: String, after: (AnalysisSubmission) -> Unit = {}): AnalysisSubmission {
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
                projectId = repository.projectId,
                revisionId = repository.revisionId,
            )
            try {
                val submission = AnalysisSubmission(analysis, created = true)
                transactionTemplate.executeWithoutResult {
                    projectGate.lockSubmissions(repository.ref)
                    // 설정을 읽은 뒤에 멈추거나 막혔을 수 있다.
                    if (!projectGate.lockReady(repository.ref)) throw RepositoryNotAllowedException()
                    if (goalRepository.isGoal(repository.ref, issueNumber)) throw GoalIssueException()
                    analysisRepository.append(analysis)
                    after(submission)
                }
                return submission
            } catch (e: ActiveAnalysisExistsException) {
                val active: Analysis? = analysisRepository.findActive(repository.ref, issueNumber)
                if (active != null) {
                    if (active.agentName != agentName) throw DifferentAnalysisAgentException()
                    val submission = AnalysisSubmission(active, created = false)
                    // 읽은 뒤에 끝났을 수 있다. 잠그고 다시 보아, 끝난 분석에 잇지 않는다.
                    val joined: Boolean = transactionTemplate.execute { analysisRepository.lockActive(active.id).also { if (it) after(submission) } }
                    if (joined) return submission
                }
            }
        }
        // 두 번 모두 겹치고 두 번 모두 그 분석이 바로 끝난 경우다. 다시 요청하면 된다.
        throw ActiveAnalysisExistsException()
    }
}
