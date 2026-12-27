package com.ade.domain

import com.ade.storage.AnalysisRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 제안 없이 질문만 낸 분석을, 저장한 답을 넘겨 이어서 분석하거나 답하지 않기로 한다. 이어서 할 수 없으면 AnalysisNotWaitingException이다.
@Component
class AnalysisContinuer(
    private val analysisReader: AnalysisReader,
    private val analysisRepository: AnalysisRepository,
    private val projectCatalog: ProjectCatalog,
    private val agentReader: AgentReader,
    private val analysisSubmitter: AnalysisSubmitter,
    private val clock: Clock,
) {
    // 답을 받을 분석을 돌려준다. 앞의 답은 새 분석을 꺼낼 때 읽어 넘긴다(AnalysisClaimer).
    // 요청의 key(ProjectWorkSubmitter)를 쓰지 않는다. 두 번 눌러도 이미 그 답으로 이어진 분석이 있으면 그것을 돌려준다.
    // 답하지 않기로 했던 것이면 거둔다. 분석을 맡기지 못했거나 새 분석이 실패하면 다시 할 일이 된다.
    fun proceed(id: AnalysisId): Analysis {
        val record: AnalysisRecord = analysisReader.read(id)
        val standing: AnswerStanding = analysisReader.readAnswerStanding(id) ?: throw AnalysisNotWaitingException()
        if (record.unanswered) throw QuestionsUnansweredException()
        if (standing.state != AnswerState.FOLLOWED_UP) {
            // 분석을 맡기지 못해도 할 일로 되돌린다.
            analysisRepository.reopen(id)
            return submit(record.analysis)
        }
        val next: AnalysisRecord = analysisReader.read(standing.newerAnalysis ?: throw AnalysisNotWaitingException())
        // 이미 시작한 분석은 그 뒤에 한 답을 모른다. 넘긴 것처럼 보이지 않게 거절한다. 아직 기다리는 분석은 시작할 때 읽는다.
        if (next.startedAt != null && record.questions.any { checkNotNull(it.answer).answeredAt > next.startedAt }) throw AnalysisNotWaitingException()
        return next.analysis
    }

    // 답하지 않기로 한다. 이미 그랬으면 그대로 둔다.
    @Transactional
    fun dismiss(id: AnalysisId) {
        // 읽기 전에 잠근다. 두 번 눌러도 처음 정한 때가 남는다.
        if (!analysisRepository.lock(id)) throw AnalysisNotFoundException()
        when (analysisReader.readAnswerStanding(id)?.state) {
            AnswerState.WAITING -> analysisRepository.dismiss(id, Instant.now(clock))
            AnswerState.DISMISSED -> {}
            AnswerState.FOLLOWED_UP, null -> throw AnalysisNotWaitingException()
        }
    }

    // 앞의 분석을 한 에이전트에 맡긴다. 이제는 분석을 맡을 수 없으면 그 저장소의 기본 분석 에이전트다.
    private fun submit(previous: Analysis): Analysis {
        val repository: TargetRepository = projectCatalog.getReady(previous.repository)
        val agent: RegisteredAgent = try {
            agentReader.readForAnalysis(previous.agentName)
        } catch (_: AgentNotRegisteredException) {
            agentReader.readDefaultForAnalysis(repository)
        } catch (_: AgentNotSuitableException) {
            agentReader.readDefaultForAnalysis(repository)
        }
        return analysisSubmitter.submit(
            repository, previous.issueNumber, agent.profile.name,
            // 접수하는 사이에 다른 화면에서 그만두었어도 거둔다. 그대로 두면 새 분석이 실패했을 때 할 일로 돌아오지 않는다.
            after = { analysisRepository.reopen(previous.id) },
        ).analysis
    }
}
