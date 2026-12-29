package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.NeedsHumanRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 사람을 기다리는 이슈와 PR에 needs-human 라벨을 붙이고, 기다릴 것이 없어지면 뗀다. 사람이 라벨을 떼면 답으로 받는다(LabelAnswerer).
// 무엇을 기다리는지는 언제나 DB에서 다시 읽는다. 화면이나 "/ade"로 답했거나 작업을 취소했으면 다음 차례에 라벨이 떨어진다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class NeedsHumanKeeper(
    private val projectCatalog: ProjectCatalog,
    private val needsHumanRepository: NeedsHumanRepository,
    private val inquiryRepository: InquiryRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val replyRepository: ReplyRepository,
    private val inquiryDesk: InquiryDesk,
    private val issueTracker: IssueTracker,
    private val labelAnswerer: LabelAnswerer,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun keepAll() = projectCatalog.findReady().forEach { repository ->
        if (repository.projectId != null) attempt(repository.ref) { keep(repository.ref, repository.projectId) }
    }

    private fun keep(repository: RepositoryRef, projectId: ProjectId) {
        val waits: List<PersonWait> = findWaits(projectId)
        val labels: Map<Int, NeedsHumanLabel> = needsHumanRepository.findLabels(projectId).associateBy { it.number }
        // 기다리는 것이 없는 프로젝트의 GitHub는 읽지 않는다.
        if (waits.isEmpty() && labels.isEmpty()) return
        val waiting: Set<Int> = waits.map { it.number }.toSet()
        labels.keys.filter { it !in waiting }.forEach { number ->
            attempt(repository, number) {
                if (projectGate.isWritable(repository)) {
                    issueTracker.removeLabel(repository, number, IssueLabel.NEEDS_HUMAN)
                    transactionTemplate.executeWithoutResult { needsHumanRepository.delete(projectId, number) }
                }
            }
        }
        val (kept: List<PersonWait>, fresh: List<PersonWait>) = waits.partition { it.number in labels }
        fresh.forEach { wait -> attempt(repository, wait.number) { attach(repository, projectId, NeedsHumanLabel(wait.number, wait.cause)) } }
        if (kept.isEmpty()) return
        // 이슈마다 묻지 않고 한 번에 읽는다. 라벨이 없는 것만 누가 뗐는지 찾는다.
        val labeled: Set<Int> = issueTracker.findLabeled(repository, IssueLabel.NEEDS_HUMAN)
        kept.forEach { wait -> attempt(repository, wait.number) { check(repository, projectId, wait, labels.getValue(wait.number), isLabeled = wait.number in labeled) } }
    }

    private fun findWaits(projectId: ProjectId): List<PersonWait> {
        val questions: Map<Int, List<Inquiry>> = needsHumanRepository.findQuestions(projectId).mapNotNull { inquiryRepository.find(it) }.filter { it.isOpen }.groupBy { checkNotNull(it.issueNumber) }
        val held: Map<Int, String> = needsHumanRepository.findHeld(projectId)
        return (questions.keys + held.keys).sorted().map { PersonWait(it, questions[it].orEmpty(), held[it]) }
    }

    private fun check(repository: RepositoryRef, projectId: ProjectId, wait: PersonWait, label: NeedsHumanLabel, isLabeled: Boolean) {
        val isSame: Boolean = label.cause == wait.cause
        if (isLabeled) {
            // 라벨을 둔 채로 답하고 또 물었다.
            if (!isSame) save(projectId, NeedsHumanLabel(wait.number, wait.cause))
            return
        }
        if (isSame && label.isDismissed && wait.triages.isEmpty()) return
        // 닫으면서 라벨을 뗐어도 답한 것이 아니다. 작업이 물은 것은 그대로 두어, 다시 열거나 화면에서 답할 수 있게 한다.
        if (!issueTracker.isOpen(repository, wait.number)) return wait.triages.forEach { closeTriage(it) }
        if (isSame && label.isDismissed) return
        // 마지막에 붙인 것으로 나오면 GitHub의 목록이 늦은 것이다.
        val removal: LabelChange = issueTracker.findLabelChange(repository, wait.number, IssueLabel.NEEDS_HUMAN)?.takeIf { !it.isAttached } ?: return
        when {
            // 서버가 떼고 저장하지 못한 채 멈췄다.
            removal.isServer -> reattach(repository, projectId, wait, label, removal, notice = null)
            wait.answerable.isEmpty() ->
                // PR을 보고 있거나 직접 병합하려고 뗀 것이다. 병합하라는 뜻으로 보지 않는다.
                if (isSame) save(projectId, label.copy(isDismissed = true)) else reattach(repository, projectId, wait, label, removal, notice = null)
            else -> when (val result: LabelAnswer = labelAnswerer.answer(repository, wait.number, wait.answerable, removal)) {
                LabelAnswer.Pending -> {}
                // 다른 것을 또 기다리면 다음 차례에 새로 붙인다.
                LabelAnswer.Accepted -> transactionTemplate.executeWithoutResult { needsHumanRepository.delete(projectId, wait.number) }
                LabelAnswer.Unrelated -> reattach(repository, projectId, wait, label, removal, notice = null)
                is LabelAnswer.Refused -> reattach(repository, projectId, wait, label, removal, result.reason)
            }
        }
    }

    // 닫은 이슈는 답을 받아도 분류하지 않는다. 다시 열면 처음부터 분류한다(IssueCollector). 답을 받는 쪽(InquiryDesk)과 같은 순서로 잠근다.
    private fun closeTriage(subject: InquirySubject.Triage) = transactionTemplate.executeWithoutResult {
        issueTriageRepository.closeAsked(subject.triageId, "답변을 기다리는 사이에 닫힌 이슈입니다.", Instant.now(clock))
        inquiryDesk.withdraw(subject)
    }

    // notice는 다시 붙인 이유로 달 댓글이다. 라벨을 떼는 자동화와 끝없이 주고받지 않게 횟수를 센다.
    private fun reattach(repository: RepositoryRef, projectId: ProjectId, wait: PersonWait, label: NeedsHumanLabel, removal: LabelChange, notice: String?) {
        val count: Int = if (label.cause == wait.cause) label.reattached + 1 else 1
        val isLast: Boolean = count > MAX_REATTACHED
        val next = NeedsHumanLabel(wait.number, wait.cause, count, isDismissed = isLast)
        if (isLast) log.warn("needs-human 라벨이 계속 떨어져 더 붙이지 않는다: repo={}, number={}, by={}", repository.name, wait.number, removal.login)
        val ending: String = if (isLast) "`${IssueLabel.NEEDS_HUMAN.text}` 라벨이 여러 번 떨어져 더는 다시 붙이지 않습니다. ADE 화면에서 답변해 주세요." else "`${IssueLabel.NEEDS_HUMAN.text}` 라벨을 다시 붙였습니다."
        val reply: Reply? = notice?.let { Reply.once("needs-human:${projectId.value}:${wait.number}:${removal.at}", repository, wait.number, "$it\n\n$ending", Instant.now(clock)) }
        if (isLast) save(projectId, next, reply) else attach(repository, projectId, next, reply)
    }

    // 라벨을 붙인 뒤 저장하지 못하면 다음에 다시 붙인다. 이미 붙은 라벨을 또 붙여도 같다.
    private fun attach(repository: RepositoryRef, projectId: ProjectId, label: NeedsHumanLabel, reply: Reply? = null) {
        if (!projectGate.isWritable(repository)) return
        issueTracker.addLabels(repository, label.number, setOf(IssueLabel.NEEDS_HUMAN))
        save(projectId, label, reply)
    }

    private fun save(projectId: ProjectId, label: NeedsHumanLabel, reply: Reply? = null) = transactionTemplate.executeWithoutResult {
        needsHumanRepository.save(projectId, label, Instant.now(clock))
        reply?.let { replyRepository.appendIfAbsent(it) }
    }

    // 하나가 안 돼도 나머지를 한다. 안 된 것은 다음에 다시 한다.
    private fun attempt(repository: RepositoryRef, number: Int? = null, work: () -> Unit) {
        try {
            work()
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("needs-human 라벨을 맞추지 못했다. 나중에 다시 한다: repo={}, number={}, {}", repository.name, number, e.toString())
        }
    }

    companion object {
        private const val MAX_REATTACHED = 3
    }
}
