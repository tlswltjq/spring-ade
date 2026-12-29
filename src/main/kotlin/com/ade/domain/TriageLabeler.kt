package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueTriageRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 분류한 결과를 GitHub 이슈의 라벨로 붙인다. 붙인 뒤 저장하지 못했으면 다시 붙이는데, 같은 라벨은 여러 번 붙여도 하나다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageLabeler(
    private val issueTriageRepository: IssueTriageRepository,
    private val selfStartJudge: SelfStartJudge,
    private val issueTracker: IssueTracker,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 하루가 지나도 붙이지 못했으면 그만둔다(예: GitHub에서 저장소를 보관했다). 댓글도 그렇다(ReplySender).
    fun labelPending() = issueTriageRepository.findUnlabeled(since = Instant.now(clock).minus(Reply.GIVE_UP_AFTER)).forEach { label(it) }

    // 하지 못했으면 다음에 다시 한다(labelPending).
    fun label(id: TriageId) {
        issueTriageRepository.find(id)?.takeIf { it.labeledAt == null && (it.status == TriageStatus.DONE || it.status == TriageStatus.FAILED) }?.let { label(it) }
    }

    private fun label(triage: IssueTriage) {
        try {
            // 막힌 프로젝트면 권한을 되찾을 때까지 두되, 하루가 지나면 그만둔다(labelPending).
            if (!projectGate.isWritable(triage.repository)) return
            // 사람의 답을 기다리는 이슈에는 붙일 것이 없다. 답에 따라 달라질 수 있어 다시 분류한 뒤에 붙인다. needs-human은 NeedsHumanKeeper가 붙인다.
            // 그사이 닫혔으면 붙이지 않는다.
            if (!triage.needsPerson) issueTracker.find(triage.repository, triage.issueNumber)?.let { issue ->
                val labels: Set<IssueLabel> = labelsFor(triage, issue)
                if (labels.isNotEmpty()) issueTracker.addLabels(triage.repository, triage.issueNumber, labels)
            }
            transactionTemplate.executeWithoutResult { issueTriageRepository.markLabeled(triage, Instant.now(clock)) }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("이슈에 라벨을 붙이지 못했다. 나중에 다시 한다: repo={}, issue={}, {}", triage.repository.name, triage.issueNumber, e.toString())
        }
    }

    // 사람이 이미 정한 종류와 등급은 그대로 둔다.
    private fun labelsFor(triage: IssueTriage, issue: OpenIssue): Set<IssueLabel> = buildSet {
        triage.result?.let { result ->
            if (IssueLabel.KINDS.none { issue.has(it) }) add(result.kind)
            if (IssueLabel.GRADES.values.none { issue.has(it) }) add(IssueLabel.GRADES.getValue(result.grade))
        }
        if (mayStartAlone(triage, issue)) add(IssueLabel.ADE)
    }

    // 완료 조건이 없는 T2에는 붙이지 않는다. 분류한 뒤에 사람이 등급을 T2로 바꿨을 수도 있어 여기에서도 본다.
    private fun mayStartAlone(triage: IssueTriage, issue: OpenIssue): Boolean {
        val result: TriageResult = triage.result?.takeIf { it.decision == TriageDecision.WORK } ?: return false
        val grade: MergeGrade = issue.grade ?: result.grade
        return !(grade == MergeGrade.T2 && result.lacksCriteria) && selfStartJudge.mayStart(triage.repository, issue, grade)
    }
}
