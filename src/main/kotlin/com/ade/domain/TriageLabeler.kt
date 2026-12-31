package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.TaskRepository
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
    private val issueFlowRepository: IssueFlowRepository,
    private val taskRepository: TaskRepository,
    private val workOverlaps: WorkOverlaps,
    private val filedIssues: FiledIssues,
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

    // 사람에게 묻지 않고 작업을 시작해도 되는 이슈. 저장소에 쓸 수 있는 사람이나 ADE가 등록한 작은 이슈(T1, T2)만이다.
    private fun mayStartAlone(triage: IssueTriage, issue: OpenIssue): Boolean {
        val result: TriageResult = triage.result?.takeIf { it.decision == TriageDecision.WORK } ?: return false
        if ((issue.grade ?: result.grade).needsPerson || issue.assignees.isNotEmpty() || !issue.author.trusted) return false
        if (issueFlowRepository.findPolicy(checkNotNull(triage.repository.projectId)).mode != IssueFlowMode.AUTO) return false
        val filed: FiledIssue? = filedIssues.find(triage.repository, issue.number)
        // ADE가 만든 이슈의 작업에서 또 발견한 것은 사람이 정한다.
        if (filed?.mayStartAlone == false) return false
        // 분류하는 사이에 사람이 이미 맡겼거나 `ade` 라벨을 붙였다가 뗐으면 사람이 정한 대로 둔다.
        if (issue.has(IssueLabel.ADE) || taskRepository.findAll(triage.repository, issue.number).isNotEmpty() || workOverlaps.findOpen(triage.repository, issue.number).isNotEmpty()) return false
        if (issueTracker.wasRemoved(triage.repository, issue.number, IssueLabel.ADE)) return false
        // 작업 중에 발견했으면 그 작업의 이슈를 쓴 사람을 본다. 쓰기 권한이 없는 사람의 글이 새 작업으로 이어지지 않게 한다.
        val origin: IssueSource.Work = filed?.source as? IssueSource.Work ?: return isWriter(triage.repository, issue.author)
        return issueTracker.findAuthor(triage.repository, origin.number)?.let { isWriter(triage.repository, it) } == true
    }

    // author_association이 COLLABORATOR여도 읽기 권한만 있을 수 있다. ADE가 등록한 이슈는 묻지 않는다.
    private fun isWriter(repository: RepositoryRef, author: IssueAuthor): Boolean = author.isServer || (author.trusted && issueTracker.canWrite(repository, author.login))
}
