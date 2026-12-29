package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// T2 이슈는 사람이 쓰거나 승인한 완료 조건이 있어야 스스로 시작한다. 없으면 초안을 보여 주고 사람에게 묻게 한다. INTENT.md가 있는 저장소에서만 확인한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class CriteriaChecker(
    private val issueTracker: IssueTracker,
    private val selfStartJudge: SelfStartJudge,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun check(triage: IssueTriage, material: TriageMaterial, result: TriageResult): TriageResult {
        if (material.intent == null || result.decision != TriageDecision.WORK) return result
        // 모델은 승인한 초안을 완료 조건으로 세지 않을 수 있다. 다시 물으면 끝나지 않는다.
        if (material.answered.any { TriageCommentWriter.isApproval(it) }) return result.copy(lacksCriteria = false, criteria = emptyList())
        // 작업 중에 ADE가 등록한 이슈의 완료 조건은 사람이 쓴 것이 아니다. 완료 조건을 물어 글로 답을 받았으면 그 답에 있는지는 모델이 본다.
        val isUnapproved: Boolean = material.isWrittenByAgent && material.answered.none { TriageCommentWriter.asksCriteria(it) }
        if (!result.lacksCriteria && !isUnapproved) return result
        val lacking: TriageResult = result.copy(lacksCriteria = true, criteria = if (result.lacksCriteria) result.criteria else result.criteria.ifEmpty { listOf(WRITTEN) })
        val asking: TriageResult = lacking.copy(decision = TriageDecision.NEEDS_CRITERIA)
        return try {
            // 분류하는 사이에 등급, 담당자, 라벨이 바뀌었을 수 있어 다시 읽는다. 닫혔으면 묻지 않는다.
            val issue: OpenIssue = issueTracker.find(triage.repository, triage.issueNumber) ?: return lacking
            val grade: MergeGrade = issue.grade ?: result.grade
            when {
                grade != MergeGrade.T2 -> lacking.copy(criteria = emptyList())
                // 사람이 라벨을 붙여야 시작하는 이슈는 그 사람이 확인한다. 초안만 보여 준다.
                !selfStartJudge.mayStart(triage.repository, issue, grade) -> lacking
                // 사람이 붙인 등급으로 묻는다. 모델이 T1이라고 했어도 T2의 질문이라, 댓글 없이 라벨만 떼면 추천대로 진행하지 않고 그 사람에게 넘긴다(UnansweredRemoval).
                else -> asking.copy(grade = grade)
            }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("스스로 시작할 이슈인지 확인하지 못했다: repo={}, issue={}, {}", triage.repository.name, triage.issueNumber, e.toString())
            when {
                result.grade != MergeGrade.T2 -> lacking.copy(criteria = emptyList())
                triage.isTrusted && runCatching { selfStartJudge.isOn(triage.repository) }.getOrDefault(true) -> asking
                else -> lacking
            }
        }
    }

    companion object {
        // 모델이 이슈에 적힌 완료 조건을 옮겨 적지 않았을 때 대신 보여 줄 것.
        private const val WRITTEN = "이슈에 적힌 완료 조건을 모두 만족합니다."
    }
}
