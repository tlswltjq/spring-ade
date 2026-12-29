package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.PullRequestRepository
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

// 적어 둔 이슈(FiledIssue)를 GitHub에 등록한다. 같은 것을 두 번 만들지 않고, 같은 이슈가 이미 있으면 만들지 않는다. 트랜잭션 밖에서 부른다.
// 만들어졌는지 모르게 된 것을 다루는 방법은 GoalPublisher와 같다. 만들라고 하기 바로 앞에 때를 적고, 때만 있고 번호가 없으면 본문의 표시로 찾아 본 뒤에만 다시 만든다.
@Component
@ConditionalOnAppMode
class IssueFiler(
    private val filedIssueRepository: FiledIssueRepository,
    private val projectRepository: ProjectRepository,
    private val goalRepository: GoalRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val issueList: IssueList,
    // 이슈를 만들고 찾는 것은 목표의 이슈와 같다.
    private val goalIssues: GoalIssues,
    private val filedIssueWriter: FiledIssueWriter,
    private val projectGate: ProjectGate,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 잠그기를 기다린 사이에 다른 곳에서 저장한 것이 보여야 한다(GoalPublisher와 같다).
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // 아직 등록하지 않은 것을 한 번씩 해 본다. 하지 못한 것은 다음에 다시 한다.
    fun fileAll() = filedIssueRepository.findPending().groupBy { it.projectId }.values.forEach { issues ->
        // 열린 이슈는 프로젝트마다 한 번만 읽는다. 그 뒤에 등록한 것은 DB에서 찾는다.
        val session: Session = open(issues.first()) ?: return@forEach
        // GitHub에 닿지 않으면 나머지도 되지 않는다.
        issues.all {
            try {
                file(it.id, session, isLate = true)
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                // 하나가 잘못돼도 다른 것은 등록한다.
                log.error("이슈를 등록하는 중 예상하지 못한 오류: repo={}, {}", session.repository.name, it.id, e)
                true
            }
        }
    }

    // 바로 등록해 보고 지금의 값을 돌려준다. 하지 못했으면 PENDING이고, 서버가 이어서 한다.
    fun file(issue: FiledIssue): FiledIssue {
        open(issue)?.let { file(issue.id, it, isLate = false) }
        return checkNotNull(filedIssueRepository.find(issue.id))
    }

    // 막혔거나 보관한 프로젝트면 null이다. 권한을 되찾을 때까지 둔다.
    private fun open(issue: FiledIssue): Session? = projectRepository.find(issue.projectId)?.ref?.takeIf { projectGate.isWritable(it) }?.let { Session(it) }

    // GitHub에 닿지 않았으면 false다. isLate면 적은 사람이 이미 "이어서 등록한다"는 답을 받았다.
    private fun file(id: String, session: Session, isLate: Boolean): Boolean {
        try {
            if (!settle(id, session.repository)) return true
            val issue: FiledIssue = filedIssueRepository.find(id)?.takeIf { it.status == FiledIssueStatus.PENDING } ?: return true
            val comparison: Comparison = compare(issue, session)
            if (comparison.duplicateOf == null) create(issue, session.repository, comparison.seen)
            else change(id) { if (it.canCreate) it.duplicateOf(comparison.duplicateOf, now(), LATE_DUPLICATE.takeIf { _ -> isLate && it.origin == IssueOrigin.SCREEN }) else null }?.let { log.info("같은 이슈가 있어 등록하지 않았다: repo={}, {}, 있던 이슈=#{}", session.repository.name, id, comparison.duplicateOf) }
        } catch (e: GitHubUnavailableException) {
            rethrowIfInterrupted(e)
            // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("이슈를 등록했는지 확인하지 못했다. 나중에 다시 본다: repo={}, {}, {}", session.repository.name, id, e.message)
            return false
        } catch (e: RepositoryAccessLostException) {
            // 권한을 되찾으면 이어서 한다.
            change(id) { if (it.status == FiledIssueStatus.PENDING) it.copy(reason = e.reason) else null }
            return false
        } catch (e: IllegalStateException) {
            rethrowIfInterrupted(e)
            // 열린 이슈를 읽을 수 없으면 같은 것이 있는지 몰라 만들지 않는다.
            log.warn("GitHub의 이슈를 읽을 수 없어 등록하지 않았다: repo={}, {}, {}", session.repository.name, id, e.toString())
            change(id) { if (it.canCreate) it.refusedFor(UNREADABLE, now()) else null }
        }
        return true
    }

    // 만들어졌는지 모르는 것을 찾아 적는다. 끝까지 읽어도 없으면 만들지 않은 것으로 적는다. 아직 알 수 없으면 false다.
    private fun settle(id: String, repository: RepositoryRef): Boolean {
        val issue: FiledIssue = filedIssueRepository.find(id)?.takeIf { it.status == FiledIssueStatus.PENDING } ?: return true
        val requestedAt: Instant = issue.issue.requestedAt ?: return true
        // 방금 만든 이슈는 목록에 늦게 나온다. 늦게 끝난 요청도 이만큼이면 끝난다.
        if (Instant.now(clock).isBefore(requestedAt.plus(LIST_LAG))) return false
        // 이미 다른 것의 번호면 저장소의 구성원이 그 본문을 고쳐 표시를 옮겨 적은 것이다.
        val number: Int? = goalIssues.findByMark(repository, filedIssueWriter.markOf(issue), requestedAt)?.takeUnless { isTaken(issue.projectId, it) }
        change(id) {
            if (!it.isAskedAt(requestedAt)) null
            else if (number != null) it.filedAs(number, now())
            else it.copy(issue = it.issue.copy(requestedAt = null))
        }
        return true
    }

    // 같은 이슈가 이미 있는지 본다. 사람이 쓴 이슈와는 제목으로만 비교한다.
    private fun compare(issue: FiledIssue, session: Session): Comparison {
        // GitHub에 올린 제목은 다듬은 것이라 적어 둔 제목과 다를 수 있다("fix #12"의 fix를 뺀다).
        val keys: Set<String> = setOf(issue.draft.titleKey, IssueDraft.keyOf(filedIssueWriter.title(issue)))
        session.openIssues.find { IssueDraft.keyOf(it.title) in keys }?.let { return Comparison(it.number) }
        val seen: MutableSet<String> = mutableSetOf()
        filedIssueRepository.findSameTitle(issue).forEach { other ->
            // 방금 만든 이슈는 목록에 늦게 나오고, 등록한 뒤에 사람이 제목을 바꿨을 수도 있어 하나씩 읽는다.
            val found: ListedIssue? = other.number?.let { issueList.find(session.repository, it) }
            // 사람이 하지 않기로 하고 닫은 것을 에이전트가 또 발견했으면 다시 등록하지 않는다. 끝내고 닫은 것이면 문제가 다시 생긴 것이다.
            if (found != null && (found.isOpen || (issue.origin == IssueOrigin.WORK && found.isDeclined))) return Comparison(found.number)
            // 아직 등록하지 않은 것은 견준 것이 아니다. 그사이 등록되면 다시 견준다.
            if (other.number != null) seen += other.id
        }
        return Comparison(duplicateOf = null, seen)
    }

    private fun create(issue: FiledIssue, repository: RepositoryRef, seen: Set<String>) {
        val pullRequest: Int? = (issue.source as? IssueSource.Work)?.let { pullRequestRepository.find(it.taskId)?.number }
        val title: String = filedIssueWriter.title(issue)
        val body: String = filedIssueWriter.body(issue, pullRequest)
        val now: Instant = reserve(issue.id, repository, seen)?.issue?.requestedAt ?: return
        val number: Int = try {
            goalIssues.create(repository, title, body)
        } catch (e: IssueRefusedException) {
            val refused: FiledIssue? = change(issue.id) { if (it.isAskedAt(now)) it.refusedFor(e.reason, now()) else null }
            log.warn("GitHub가 이슈를 만들지 않았다: repo={}, {}, {}번째, {}", repository.name, issue.id, refused?.issue?.refusals, e.reason)
            return
        } catch (e: GitHubUnavailableException) {
            rethrowIfInterrupted(e)
            // 요청이 늦게 나갔을 수 있다. 찾을 때까지 기다리는 것은 지금부터 센다.
            change(issue.id) { if (it.isAskedAt(now)) it.copy(issue = it.issue.copy(requestedAt = now())) else null }
            throw e
        }
        change(issue.id) { if (it.status == FiledIssueStatus.PENDING) it.filedAs(number, now()) else null }
        log.info("이슈를 등록했다: repo={}, #{}, {}, 출처={}, 단계={}", repository.name, number, issue.id, issue.origin, issue.depth)
    }

    // 만들라고 할 것을 정하고 때를 적는다. 그사이 다른 곳에서 먼저 시작했거나, 저장소를 막았거나, 같은 제목의 것(seen은 이미 견준 것)을 등록했으면 null이다. 다음에 다시 견준다.
    // 같은 제목의 둘을 함께 만들지 않게 프로젝트마다 하나씩 정한다.
    private fun reserve(id: String, repository: RepositoryRef, seen: Set<String>): FiledIssue? = transactionTemplate.execute<FiledIssue?> {
        projectGate.lockSubmissions(repository)
        if (!projectGate.lockWritable(repository)) return@execute null
        val issue: FiledIssue = filedIssueRepository.lock(id)?.takeIf { it.canCreate } ?: return@execute null
        if (filedIssueRepository.findSameTitle(issue).any { it.id !in seen && it.mayExist }) return@execute null
        // 앞의 잠금을 기다린 뒤의 때다. 요청은 이 바로 뒤에 나간다.
        issue.copy(issue = issue.issue.copy(requestedAt = now())).also { filedIssueRepository.update(it) }
    }

    private fun isTaken(projectId: ProjectId, number: Int): Boolean =
        filedIssueRepository.findByNumber(projectId, number) != null || goalRepository.findByIssue(projectId, number) != null || goalRepository.findIssue(projectId, number) != null

    // 잠그고 지금의 값을 고친다. 고친 값을 돌려준다. update가 null이면 고치지 않고 null을 돌려준다.
    private fun change(id: String, update: (FiledIssue) -> FiledIssue?): FiledIssue? =
        transactionTemplate.execute<FiledIssue?> { filedIssueRepository.lock(id)?.let(update)?.also { filedIssueRepository.update(it) } }

    // DB에 적히는 자리까지만 쓴다. 다시 읽은 값과 견준다.
    private fun now(): Instant = Instant.now(clock).truncatedTo(ChronoUnit.MICROS)

    private val FiledIssue.canCreate: Boolean get() = status == FiledIssueStatus.PENDING && issue.requestedAt == null

    // GitHub에 이미 있거나, 있을 수 있는지.
    private val FiledIssue.mayExist: Boolean get() = number != null || (status == FiledIssueStatus.PENDING && issue.requestedAt != null)

    private fun FiledIssue.isAskedAt(time: Instant): Boolean = status == FiledIssueStatus.PENDING && issue.requestedAt == time

    private inner class Session(val repository: RepositoryRef) {
        // 여기에 없어도 견줄 것이 있을 수 있다(findSameTitle).
        val openIssues: List<ListedIssue> by lazy(LazyThreadSafetyMode.NONE) { issueList.findAllOpen(repository) }
    }

    // seen은 견주어 보니 같은 이슈가 아니거나 이미 끝난 것이다.
    private class Comparison(val duplicateOf: Int?, val seen: Set<String> = emptySet())

    companion object {
        // token을 받는 것과 이슈를 만드는 요청이 저마다 길어야 1분이고(GitHubRestClient), 만든 이슈는 목록에 늦게 나온다.
        private val LIST_LAG: Duration = Duration.ofMinutes(5)
        private const val LATE_DUPLICATE = "그사이 제목이 같은 이슈가 생겨 등록하지 않았습니다. 다른 문제면 제목을 바꿔 다시 등록해 주세요."
        private const val UNREADABLE = "GitHub에서 이슈를 읽을 수 없습니다. App이 이 저장소를 볼 수 있는지, 저장소가 이슈를 쓰는지 확인해 주세요."
    }
}
