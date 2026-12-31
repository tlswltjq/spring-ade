package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.NeedsHumanRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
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

    // 지난번에 뗀 기록 없이 라벨이 사라져 있던 이슈. 서버를 다시 켜면 한 번 더 기다린다.
    private val vanished: MutableSet<Pair<ProjectId, Int>> = ConcurrentHashMap.newKeySet()

    fun keepAll() = projectCatalog.findReady().forEach { repository ->
        if (repository.projectId != null) attempt(repository.ref) { keep(repository.ref, repository.projectId) }
    }

    private fun keep(repository: RepositoryRef, projectId: ProjectId) {
        val now: Instant = Instant.now(clock)
        needsHumanRepository.findUnpostedTriages(projectId, before = now.minus(POST_WITHIN)).forEach { (number, triageId) ->
            attempt(repository, number) { if (issueTracker.findLabels(repository, number) == null) closeTriage(InquirySubject.Triage(triageId)) }
        }
        val waits: List<PersonWait> = findWaits(projectId)
        val labels: Map<Int, NeedsHumanLabel> = needsHumanRepository.findLabels(projectId).associateBy { it.number }
        // 기다리는 것이 없는 프로젝트의 GitHub는 읽지 않는다.
        if (waits.isEmpty() && labels.isEmpty()) return
        val waiting: Set<Int> = waits.map { it.number }.toSet()
        labels.values.filter { it.number !in waiting }.forEach { label -> attempt(repository, label.number) { finish(repository, projectId, label) } }
        val (kept: List<PersonWait>, fresh: List<PersonWait>) = waits.partition { it.number in labels }
        fresh.forEach { wait -> attempt(repository, wait.number) { start(repository, projectId, wait) } }
        // 닫힌 이슈는 사람이 다시 열 때까지 그대로다. 자주 확인하지 않는다.
        val due: List<PersonWait> = kept.filter { wait -> labels.getValue(wait.number).closedAt?.isAfter(now.minus(CHECK_CLOSED_EVERY)) != true }
        if (due.isEmpty()) return
        // 이슈마다 묻지 않고 한 번에 읽는다. 라벨이 없는 것만 누가 뗐는지 찾는다.
        val labeled: Set<Int> = issueTracker.findLabeled(repository, IssueLabel.NEEDS_HUMAN)
        due.forEach { wait -> attempt(repository, wait.number) { check(repository, projectId, wait, labels.getValue(wait.number), isLabeled = wait.number in labeled) } }
    }

    private fun findWaits(projectId: ProjectId): List<PersonWait> {
        val questions: Map<Int, List<Inquiry>> = needsHumanRepository.findQuestions(projectId).mapNotNull { inquiryRepository.find(it) }.filter { it.isOpen }.groupBy { checkNotNull(it.issueNumber) }
        val held: Map<Int, String> = needsHumanRepository.findHeld(projectId)
        return (questions.keys + held.keys).sorted().map { PersonWait(it, questions[it].orEmpty(), held[it]) }
    }

    // 기다릴 것이 없어졌다.
    private fun finish(repository: RepositoryRef, projectId: ProjectId, label: NeedsHumanLabel) {
        if (!projectGate.isWritable(repository)) return
        if (!label.isByPerson) issueTracker.removeLabel(repository, label.number, IssueLabel.NEEDS_HUMAN)
        transactionTemplate.executeWithoutResult { needsHumanRepository.delete(projectId, label.number) }
    }

    // 새로 기다린다.
    private fun start(repository: RepositoryRef, projectId: ProjectId, wait: PersonWait) {
        val label = NeedsHumanLabel(wait.number, wait.cause)
        val last: LabelChange? = issueTracker.findLabelChange(repository, wait.number, IssueLabel.NEEDS_HUMAN)
        when {
            last == null || last.isServer -> attach(repository, projectId, label)
            // 사람이 다른 이유로 붙여 두었을 수 있다. 답을 받은 뒤에도 떼지 않는다.
            last.isAttached -> save(projectId, label.copy(isByPerson = true))
            wait.answerable.isEmpty() -> attach(repository, projectId, label)
            // 라벨을 붙이고 저장하지 못한 채 멈춘 사이에 사람이 답하고 뗐을 수 있다.
            else -> answer(repository, projectId, wait, label, last)
        }
    }

    private fun check(repository: RepositoryRef, projectId: ProjectId, wait: PersonWait, saved: NeedsHumanLabel, isLabeled: Boolean) {
        val wasVanished: Boolean = vanished.remove(projectId to wait.number)
        // 라벨을 둔 채로 답하고 또 물었을 수 있다.
        val label: NeedsHumanLabel = saved.forCause(wait.cause)
        if (isLabeled) {
            val next: NeedsHumanLabel = label.copy(closedAt = null)
            if (next != saved) save(projectId, next)
            return
        }
        if (label.isDismissed && wait.triages.isEmpty()) return
        val names: Set<String>? = issueTracker.findLabels(repository, wait.number)
        if (names == null) {
            // 닫으면서 라벨을 뗐어도 답한 것이 아니다. 작업이 물은 것은 그대로 두어, 다시 열거나 화면에서 답할 수 있게 한다.
            save(projectId, saved.copy(closedAt = Instant.now(clock)))
            return wait.triages.forEach { closeTriage(it) }
        }
        // 붙어 있으면 앞에서 읽은 목록이 늦은 것이다.
        if (label.isDismissed || names.any { IssueLabel.NEEDS_HUMAN.matches(it) }) return
        val last: LabelChange? = issueTracker.findLabelChange(repository, wait.number, IssueLabel.NEEDS_HUMAN)
        when {
            // 닫으면서 떼거나 닫혀 있는 동안 뗐고, 그 뒤에 다시 열었다.
            saved.closedAt != null && last?.at?.isAfter(saved.closedAt) != true -> attach(repository, projectId, label)
            // 뗀 기록이 없다. 저장소에서 라벨을 지웠거나 기록이 늦은 것이다. 다음에도 그러면 다시 붙인다.
            last == null || last.isAttached -> if (wasVanished) reattach(repository, projectId, label) else vanished += projectId to wait.number
            // 서버가 떼고 저장하지 못한 채 멈췄다.
            last.isServer -> reattach(repository, projectId, label)
            wait.answerable.isEmpty() ->
                // PR을 보고 있거나 직접 병합하려고 뗀 것이다. 병합하라는 뜻으로 보지 않는다.
                if (label.cause == saved.cause) save(projectId, label.copy(isDismissed = true)) else attach(repository, projectId, label)
            else -> answer(repository, projectId, wait, label, last)
        }
    }

    private fun answer(repository: RepositoryRef, projectId: ProjectId, wait: PersonWait, label: NeedsHumanLabel, removal: LabelChange) {
        when (val result: LabelAnswer = labelAnswerer.answer(repository, wait.number, wait.answerable, removal, label.readUntil)) {
            LabelAnswer.Pending -> {}
            LabelAnswer.Accepted ->
                // PR을 병합할지가 남아 있어도 사람이 이미 보고 뗀 것이다.
                if (wait.heldCause != null) save(projectId, label.forCause(wait.heldCause).copy(isDismissed = true))
                // 다른 것을 또 기다리면 다음 차례에 새로 붙인다.
                else transactionTemplate.executeWithoutResult { needsHumanRepository.delete(projectId, wait.number) }
            LabelAnswer.Unrelated -> attach(repository, projectId, label)
            is LabelAnswer.Refused -> reattach(repository, projectId, label.copy(readUntil = result.readUntil ?: label.readUntil), removal, result.reason)
        }
    }

    // 닫은 이슈는 답을 받아도 분류하지 않는다. 다시 열면 처음부터 분류한다(IssueCollector). 답을 받는 쪽(InquiryDesk)과 같은 순서로 잠근다.
    private fun closeTriage(subject: InquirySubject.Triage) = transactionTemplate.executeWithoutResult {
        issueTriageRepository.closeAsked(subject.triageId, "답변을 기다리는 사이에 닫힌 이슈입니다.", Instant.now(clock))
        inquiryDesk.withdraw(subject)
    }

    // notice는 다시 붙인 이유로 달 댓글이다. 라벨을 떼는 자동화와 끝없이 주고받지 않게 횟수를 센다.
    private fun reattach(repository: RepositoryRef, projectId: ProjectId, label: NeedsHumanLabel, removal: LabelChange? = null, notice: String? = null) {
        if (!projectGate.isWritable(repository)) return
        val next: NeedsHumanLabel = label.copy(reattached = label.reattached + 1, isDismissed = label.reattached >= MAX_REATTACHED)
        if (next.isDismissed) log.warn("needs-human 라벨이 계속 떨어져 더 붙이지 않는다: repo={}, number={}, by={}", repository.name, label.number, removal?.login)
        if (notice != null && removal != null) {
            val ending: String = if (next.isDismissed) "`${IssueLabel.NEEDS_HUMAN.text}` 라벨이 여러 번 떨어져 더는 다시 붙이지 않습니다. ADE 화면에서 답변해 주세요." else "`${IssueLabel.NEEDS_HUMAN.text}` 라벨을 다시 붙였습니다."
            val reply: Reply = Reply.once("needs-human:${projectId.value}:${label.number}:${removal.at}", repository, label.number, "$notice\n\n$ending", Instant.now(clock))
            // 라벨부터 붙이면, 여기에서 멈췄을 때 이유를 알리지 못한다. 같은 이유는 한 번만 달린다.
            transactionTemplate.executeWithoutResult { replyRepository.appendIfAbsent(reply) }
        }
        if (next.isDismissed) save(projectId, next) else attach(repository, projectId, next)
    }

    // 라벨을 붙인 뒤 저장하지 못하면 다음에 다시 붙인다. 이미 붙은 라벨을 또 붙여도 같다.
    private fun attach(repository: RepositoryRef, projectId: ProjectId, label: NeedsHumanLabel) {
        if (!projectGate.isWritable(repository)) return
        issueTracker.addLabels(repository, label.number, setOf(IssueLabel.NEEDS_HUMAN))
        save(projectId, label.copy(isByPerson = false, closedAt = null))
    }

    private fun save(projectId: ProjectId, label: NeedsHumanLabel) = transactionTemplate.executeWithoutResult { needsHumanRepository.save(projectId, label, Instant.now(clock)) }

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
        private val CHECK_CLOSED_EVERY: Duration = Duration.ofMinutes(5)

        // 질문의 댓글을 이만큼 달지 못하면 이슈가 없어졌는지 본다.
        private val POST_WITHIN: Duration = Duration.ofMinutes(10)
    }
}
