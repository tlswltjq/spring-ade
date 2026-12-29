package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// Goal과 나눈 이슈를 GitHub에 이슈로 만들고 닫는다. 같은 것을 두 번 만들지 않는다. 트랜잭션 밖에서 부른다.
// 만들라고 하기 바로 앞에 때(issue_requested_at)를 적고, 답을 받으면 번호를 적는다. 때만 있으면 만들어졌는지 모르는 것이라, 본문의 표시로 찾아 본 뒤에만 다시 만든다.
@Component
@ConditionalOnAppMode
class GoalPublisher(
    private val goalRepository: GoalRepository,
    private val filedIssueRepository: FiledIssueRepository,
    private val projectRepository: ProjectRepository,
    private val goalIssues: GoalIssues,
    private val goalIssueWriter: GoalIssueWriter,
    private val projectGate: ProjectGate,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 기본값(REPEATABLE READ)이면 프로젝트를 읽은 때의 이슈가 보여, Goal을 잠그기를 기다린 사이에 다른 서버가 만들기 시작한 것을 또 만든다.
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // Goal 자신의 이슈. 이미 만들었으면 Published다. 끝났거나 상한에 닿은 Goal이면 새로 만들지 않고 Pending이다.
    fun publish(goal: Goal): Publication = publish(Target(goal.id, issueId = null))

    // 나눈 이슈. Goal의 이슈가 먼저 있어야 한다. 없으면 Pending이다.
    fun publish(goal: Goal, issue: GoalIssue): Publication = publish(Target(goal.id, issue.id))

    // 이슈를 닫고 닫은 때를 적는다. 닿지 않으면 다음에 다시 하도록 false다. 만들지 않은 것이면 아무것도 하지 않고 true다.
    // 만들어졌는지 모르는 것이면 찾아 본 뒤에 닫는다. 찾을 수 있을 때까지는 false다.
    fun close(goal: Goal): Boolean = close(Target(goal.id, issueId = null))

    fun close(goal: Goal, issue: GoalIssue): Boolean = close(Target(goal.id, issue.id))

    private fun publish(target: Target): Publication {
        val slot: Slot = read(target) ?: return Publication.Pending
        slot.publication.number?.let { return Publication.Published(it) }
        val repository: RepositoryRef = findWritable(slot) ?: return Publication.Pending
        return try {
            if (!settle(target, slot, repository)) return Publication.Pending
            read(target)?.publication?.number?.let { Publication.Published(it) } ?: create(target, repository)
        } catch (e: GitHubUnavailableException) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("이슈를 만들었는지 확인하지 못했다. 나중에 다시 본다: repo={}, {}, {}", repository.name, target, e.message)
            Publication.Pending
        }
    }

    private fun close(target: Target): Boolean {
        val slot: Slot = read(target) ?: return true
        if (slot.publication.closedAt != null || (slot.publication.number == null && slot.publication.requestedAt == null)) return true
        val repository: RepositoryRef = findWritable(slot) ?: return false
        try {
            if (!settle(target, slot, repository)) return false
            goalIssues.close(repository, read(target)?.publication?.number ?: return true, slot.isDone)
        } catch (e: GitHubUnavailableException) {
            rethrowIfInterrupted(e)
            log.warn("이슈를 닫지 못했다. 나중에 다시 한다: repo={}, {}, {}", repository.name, target, e.message)
            return false
        } catch (e: IssueRefusedException) {
            log.warn("GitHub가 이슈를 닫지 않았다. 나중에 다시 한다: repo={}, {}, {}", repository.name, target, e.reason)
            return false
        }
        change(target) { it.publication.copy(closedAt = Instant.now(clock)) }
        return true
    }

    // 만들어졌는지 모르는 것을 찾아 적는다. 끝까지 읽어도 없으면 만들지 않은 것으로 적는다. 아직 알 수 없으면 false다.
    private fun settle(target: Target, slot: Slot, repository: RepositoryRef): Boolean {
        val asked: IssuePublication = slot.publication
        if (asked.number != null || asked.requestedAt == null) return true
        // 방금 만든 이슈는 목록에 늦게 나온다. 늦게 끝난 요청도 이만큼이면 끝난다.
        if (Instant.now(clock).isBefore(asked.requestedAt.plus(LIST_LAG))) return false
        // 이미 다른 것의 번호면 저장소의 구성원이 그 본문을 고쳐 표시를 옮겨 적은 것이다.
        val number: Int? = goalIssues.findByMark(repository, markOf(slot), asked.requestedAt)?.takeUnless { isTaken(slot.goal.projectId, it) }
        change(target) {
            if (!it.publication.isAskedAt(asked.requestedAt)) null
            else if (number != null) it.publication.copy(number = number)
            else it.publication.copy(requestedAt = null)
        }
        return true
    }

    private fun create(target: Target, repository: RepositoryRef): Publication {
        // DB에 적히는 자리까지만 쓴다. 다시 읽은 값과 견준다.
        val now: Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)
        // 그사이 Goal이 끝났거나, 다른 곳에서 먼저 시작했거나, 저장소를 막았으면 만들지 않는다.
        val slot: Slot = change(target, repository) { if (it.canCreate) it.publication.copy(requestedAt = now) else null } ?: return Publication.Pending
        val number: Int = try {
            with(goalIssueWriter) {
                if (slot.issue == null) goalIssues.create(repository, title(slot.goal), body(slot.goal))
                else goalIssues.create(repository, title(slot.issue), body(slot.issue, checkNotNull(slot.goal.issue.number)))
            }
        } catch (e: IssueRefusedException) {
            val refusals: Int = slot.publication.refusals + 1
            change(target) { if (it.publication.isAskedAt(now)) it.publication.copy(requestedAt = null, refusals = refusals) else null }
            log.warn("GitHub가 이슈를 만들지 않았다: repo={}, {}, {}번째, {}", repository.name, target, refusals, e.reason)
            return if (refusals >= IssuePublication.MAX_REFUSALS) Publication.Refused(e.reason) else Publication.Pending
        } catch (e: GitHubUnavailableException) {
            rethrowIfInterrupted(e)
            // 요청이 늦게 나갔을 수 있다. 찾을 때까지 기다리는 것은 지금부터 센다.
            change(target) { if (it.publication.isAskedAt(now)) it.publication.copy(requestedAt = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)) else null }
            throw e
        }
        // 만드는 사이에 멈췄어도 적는다. 적어야 닫을 수 있다.
        change(target) { if (it.publication.number == null) it.publication.copy(number = number) else null }
        return Publication.Published(number)
    }

    private fun markOf(slot: Slot): String = if (slot.issue == null) goalIssueWriter.markOf(slot.goal) else goalIssueWriter.markOf(slot.issue)

    private fun isTaken(projectId: ProjectId, number: Int): Boolean =
        goalRepository.findByIssue(projectId, number) != null || goalRepository.findIssue(projectId, number) != null || filedIssueRepository.findByNumber(projectId, number) != null

    // 막혔거나 보관한 프로젝트면 null이다. 권한을 되찾을 때까지 둔다.
    private fun findWritable(slot: Slot): RepositoryRef? = projectRepository.find(slot.goal.projectId)?.ref?.takeIf { projectGate.isWritable(it) }

    private fun read(target: Target): Slot? = goalRepository.find(target.goalId)?.let { slotOf(it, target) }

    // Goal을 잠그고 지금의 값을 고친다. 고치기 전의 값을 돌려준다. update가 null이면 고치지 않고 null을 돌려준다.
    // writable이 있으면 그 저장소에 써도 되는지도 함께 잠그고 본다. 프로젝트를 Goal보다 먼저 잠근다.
    private fun change(target: Target, writable: RepositoryRef? = null, update: (Slot) -> IssuePublication?): Slot? = transactionTemplate.execute<Slot?> {
        if (writable != null && !projectGate.lockWritable(writable)) return@execute null
        val slot: Slot = goalRepository.lock(target.goalId)?.let { slotOf(it, target) } ?: return@execute null
        val changed: IssuePublication = update(slot) ?: return@execute null
        if (slot.issue == null) goalRepository.update(slot.goal.copy(issue = changed, updatedAt = Instant.now(clock)))
        else goalRepository.updateIssue(slot.issue.copy(issue = changed))
        slot
    }

    private fun slotOf(goal: Goal, target: Target): Slot? {
        if (target.issueId == null) return Slot(goal, issue = null)
        return goalRepository.findIssues(goal.id).find { it.id == target.issueId }?.let { Slot(goal, it) }
    }

    private fun IssuePublication.isAskedAt(time: Instant): Boolean = number == null && requestedAt == time

    // 만들 것 하나. issueId가 없으면 Goal 자신의 이슈다.
    private data class Target(val goalId: GoalId, val issueId: String?) {
        override fun toString(): String = issueId ?: goalId.value
    }

    // 읽은 때의 값.
    private class Slot(val goal: Goal, val issue: GoalIssue?) {
        val publication: IssuePublication get() = issue?.issue ?: goal.issue

        // 하지 못한 이슈를 끝낸 것으로 닫지 않는다.
        val isDone: Boolean get() = if (issue == null) goal.status == GoalStatus.DONE else issue.status == GoalIssueStatus.DONE

        val canCreate: Boolean
            get() = publication.number == null && publication.requestedAt == null && goal.status.isRunnable && (issue == null || (issue.status == GoalIssueStatus.OPEN && goal.issue.number != null))
    }

    companion object {
        // 요청 하나는 길어야 1분이다(GitHubRestClient).
        private val LIST_LAG: Duration = Duration.ofMinutes(2)
    }
}

// 이슈를 만들어 본 결과.
sealed interface Publication {
    data class Published(val number: Int) : Publication

    // 닿지 않았거나 만들어졌는지 아직 모른다. 다음에 다시 한다.
    data object Pending : Publication

    // 여러 번 거절당했다. 사람이 저장소나 권한을 고쳐야 한다. 다시 부르면 한 번 더 해 본다.
    data class Refused(val reason: String) : Publication
}
