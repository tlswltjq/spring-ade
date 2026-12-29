package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// `ade` 라벨이 붙은 이슈 하나의 작업을 시작한다. 시작할 수 없으면 이유를 이슈에 알리고, 조금 뒤에 할 수 있으면 아무것도 남기지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class AssignmentStarter(
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val issueFlowRepository: IssueFlowRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val inquiryRepository: InquiryRepository,
    private val goalRepository: GoalRepository,
    private val taskRepository: TaskRepository,
    private val replyRepository: ReplyRepository,
    private val issueTracker: IssueTracker,
    private val adeLabelReader: AdeLabelReader,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
    private val workOverlaps: WorkOverlaps,
    private val pullRequestTracker: PullRequestTracker,
    private val assignmentCommentWriter: AssignmentCommentWriter,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 먼저 끝나야 할 이슈가 있어, 이때까지 다시 묻지 않는 것.
    private val blockedUntil: MutableMap<Pair<ProjectId, Int>, Instant> = ConcurrentHashMap()

    // 라벨을 붙인 뒤에 물은 이슈를 다시 분류하는 것을 기다리기 시작한 때.
    private val triagingSince: MutableMap<Pair<ProjectId, Int>, Instant> = ConcurrentHashMap()

    fun start(repository: TargetRepository, projectId: ProjectId, issue: OpenIssue, label: AdeLabel) {
        val active: Task? = taskRepository.findActive(repository.ref, issue.number, scope = null)
        // 라벨을 뗐다가 다시 붙였는데 앞의 작업이 아직 멈추는 중이면 기다린다. 멈추는 작업을 이어받으면 시작하지 않은 것이 된다.
        if (active?.cancelRequested == true) return
        // 기다려도 바뀌지 않는 이유는 순서와 상관없이 바로 알린다. 진행 중인 작업이 있으면 끝난 뒤에 알린다. 시작하지 않았다고 하면 그 작업이 멈춘 것으로 읽힌다.
        if (!label.isAllowed) {
            if (active == null) refuse(repository.ref, issue, label, assignmentCommentWriter.notWriter(checkNotNull(label.by)))
            return
        }
        if (isInActiveGoal(projectId, issue.number)) return refuse(repository.ref, issue, label, AssignmentCommentWriter.GOAL_PART)
        if (isBeingTriaged(projectId, issue)) return
        // 라벨을 붙인 뒤에 분류하다가 사람에게 물은 것.
        val asked: Inquiry? = issueTriageRepository.findByIssue(projectId, issue.number)?.let { inquiryRepository.findAll(InquirySubject.Triage(it.id)).lastOrNull() }?.takeIf { isAskedAfter(it, label) }
        if (asked != null && isAwaitingAnswer(projectId, issue.number, asked)) return
        // 라벨을 붙인 사람은 이 결과를 보지 못했다. 진행하지 말라고 답했을 수도 있다.
        if (asked?.answer != null && active == null && issueTriageRepository.findByIssue(projectId, issue.number)?.result?.decision.let { it != null && it != TriageDecision.WORK }) {
            return refuse(repository.ref, issue, label, AssignmentCommentWriter.NOT_WORK)
        }
        // 시작하기를 기다리는 작업이 이미 있으면 다음에 한다. 이 이슈에서 진행 중인 작업이면 새로 만들지 않으므로 그대로 이어받는다.
        if (active == null && issueAssignmentRepository.hasQueued(projectId)) return
        if (isBlocked(repository.ref, projectId, issue.number)) return
        // 목록을 읽은 뒤에 라벨이나 담당자가 바뀌었을 수 있다.
        val now: OpenIssue = issueTracker.find(repository.ref, issue.number)?.takeIf { it.isForAde } ?: return
        if (now.updatedAt != issue.updatedAt && adeLabelReader.read(repository.ref, projectId, now)?.at != label.at) return
        val isByWriter: Boolean = isWriter(repository.ref, now.author)
        // ADE가 스스로 라벨을 붙인 뒤에 사람이 등급을 바꿨거나, 작성자가 권한을 잃었을 수 있다.
        if (label.by == null && now.grade?.needsPerson != false) return refuse(repository.ref, now, label, AssignmentCommentWriter.NOT_SMALL)
        if (label.by == null && !isByWriter) return refuse(repository.ref, now, label, AssignmentCommentWriter.AUTHOR_NOT_WRITER)
        // 차례를 기다리는 사이에 권한을 잃었을 수 있다.
        if (label.by != null && !issueTracker.canWrite(repository.ref, label.by)) return refuse(repository.ref, now, label, assignmentCommentWriter.notWriter(label.by))
        val approved: ApprovedText? = if (isByWriter) null else {
            val text: IssueText = issueTracker.findText(repository.ref, issue.number) ?: return
            // GitHub의 시각은 초 단위다. 같은 초에 고쳤으면 라벨을 붙인 사람이 보았는지 알 수 없다.
            if (text.editedAt?.isBefore(label.at) == false) return refuse(repository.ref, now, label, AssignmentCommentWriter.EDITED)
            ApprovedText(text.title, text.body)
        }
        submit(repository, projectId, now, label, findSeenGrade(repository.ref, now, label), approved)?.let { refuse(repository.ref, now, label, it) }
    }

    // 라벨을 붙인 사람이 보고 승인한 등급. 큰 변경(T3, T4)의 등급이 `ade`보다 나중에 붙었으면 그 사람은 보지 못했다. 그때는 PR에서 다시 묻는다.
    private fun findSeenGrade(repository: RepositoryRef, issue: OpenIssue, label: AdeLabel): MergeGrade? {
        val grade: MergeGrade = issue.grade ?: return null
        if (label.by == null || !grade.needsPerson) return grade
        val graded: Labeler = issueTracker.findLabeler(repository, issue.number, IssueLabel.GRADES.getValue(grade)) ?: return null
        // 사람이 두 라벨을 함께 붙이면 시각이 같다.
        return grade.takeIf { graded.at.isBefore(label.at) || (graded.at == label.at && !graded.isServer) }
    }

    // 끝났거나 중단한 목표의 이슈는 따로 맡길 수 있다(TaskSubmitter).
    private fun isInActiveGoal(projectId: ProjectId, number: Int): Boolean = goalRepository.findIssue(projectId, number)?.let { goalRepository.find(it.goalId) }?.status?.isEnded == false

    // 방금 등록한 이슈면 분류가 끝나 등급이 붙기를 기다린다. 분류가 오래 걸리면 그대로 시작한다.
    private fun isBeingTriaged(projectId: ProjectId, issue: OpenIssue): Boolean =
        issue.createdAt.isAfter(Instant.now(clock).minus(TRIAGE_WAIT)) && !issueTriageRepository.isSettled(projectId, issue.number)

    // 질문이 이슈에 달린 뒤에 라벨을 붙였으면, 질문을 보고도 답하지 않고 맡긴 것이다. 아직 달지 않은 질문은 볼 수 없다.
    private fun isAskedAfter(asked: Inquiry, label: AdeLabel): Boolean = replyRepository.findSentAt(asked)?.isBefore(label.at) != true

    // 답을 받아 다시 분류할 때까지 기다린다. 닫았다가 다시 연 이슈도 다시 분류한다. 그것이 오래 걸리면 그대로 시작한다.
    private fun isAwaitingAnswer(projectId: ProjectId, number: Int, asked: Inquiry): Boolean {
        val key: Pair<ProjectId, Int> = projectId to number
        if (asked.isOpen || issueTriageRepository.isSettled(projectId, number)) {
            triagingSince -= key
            return asked.isOpen
        }
        val now: Instant = Instant.now(clock)
        return triagingSince.getOrPut(key) { now }.isAfter(now.minus(TRIAGE_WAIT))
    }

    // 막던 이슈가 닫혀도 이 이슈는 바뀌지 않는다. 그래서 가끔 다시 묻는다.
    private fun isBlocked(repository: RepositoryRef, projectId: ProjectId, number: Int): Boolean {
        val key: Pair<ProjectId, Int> = projectId to number
        val now: Instant = Instant.now(clock)
        blockedUntil.values.removeIf { !it.isAfter(now) }
        if (key in blockedUntil) return true
        val isBlocked: Boolean = issueTracker.findOpenBlockers(repository, number).isNotEmpty()
        if (isBlocked) blockedUntil[key] = now.plus(BLOCKED_WAIT)
        return isBlocked
    }

    // GitHub가 조직 구성원이나 협업자라고 해도 읽기 권한만 있을 수 있다. 그런 사람은 라벨을 붙인 뒤에 글을 고쳐 다른 일을 시킬 수 있다.
    private fun isWriter(repository: RepositoryRef, author: IssueAuthor): Boolean = author.isServer || (author.trusted && issueTracker.canWrite(repository, author.login))

    // 시작하지 못했으면 이유를 돌려준다. 그사이 설정이나 프로젝트가 바뀌었으면 아무것도 하지 않는다. rechecked는 열린 PR을 GitHub에서 다시 읽은 뒤라는 뜻이다.
    private fun submit(repository: TargetRepository, projectId: ProjectId, issue: OpenIssue, label: AdeLabel, grade: MergeGrade?, approved: ApprovedText?, rechecked: Boolean = false): String? {
        var isNew = false
        try {
            val order = TaskOrder(repository, issue.number, scope = null, instruction = null, agentReader.resolveName(repository, null), after = emptyList())
            taskSubmitter.submit(
                order,
                before = { requireOn(projectId, label) },
                onCreated = {
                    workOverlaps.requireNoneOpen(it)
                    isNew = true
                },
                after = { task ->
                    // 이미 연 PR을 고치는 일이라 이 이슈의 작업을 새로 시작한 것이 아니다.
                    if (task.fixNumber > 0) throw FixInProgressException()
                    if (task.cancelRequested) throw NotNowException()
                    val earlier: IssueAssignment? = if (isNew) null else issueAssignmentRepository.findByTask(task.id)
                    // 진행 중인 작업은 앞에서 읽은 글로 이어 한다.
                    if (!isNew && approved != null && earlier?.approved?.isSame(approved) != true) throw TextChangedException(isHeld = earlier?.isReleased == false)
                    val text: ApprovedText? = approved ?: earlier?.approved
                    val now: Instant = Instant.now(clock)
                    issueAssignmentRepository.append(assignmentOf(repository.ref, issue, label, now, grade, text, taskId = task.id))
                    replyRepository.append(Reply.of(repository.ref, issue.number, assignmentCommentWriter.started(task, label, issue.grade, isApproved = text != null, isNew), now))
                },
            )
            log.info("`ade` 라벨이 붙은 이슈의 작업을 시작했다: repo={}, issue={}", repository.name, issue.number)
            return null
        } catch (_: NotNowException) {
            return null
        } catch (_: RepositoryNotAllowedException) {
            return null
        } catch (_: ActiveTaskExistsException) {
            return null
        } catch (e: WorkOverlapException) {
            // 방금 병합하거나 닫은 PR일 수 있다. GitHub에 연결할 수 없으면 나중에 다시 한다.
            val pullRequests: List<WorkOverlap> = e.overlaps.filter { it.kind == OverlapKind.PULL_REQUEST }
            if (rechecked || pullRequests.isEmpty()) return assignmentCommentWriter.overlapping(e.overlaps)
            pullRequests.forEach { refresh(TaskId(it.id)) }
            return submit(repository, projectId, issue, label, grade, approved, rechecked = true)
        } catch (_: GoalIssueException) {
            return AssignmentCommentWriter.GOAL
        } catch (_: FixInProgressException) {
            return AssignmentCommentWriter.FIXING
        } catch (e: TextChangedException) {
            return if (e.isHeld) AssignmentCommentWriter.TEXT_CHANGED else AssignmentCommentWriter.TEXT_CHANGED_UNHELD
        } catch (_: DifferentInstructionException) {
            return AssignmentCommentWriter.ANOTHER_ACTIVE
        } catch (_: DifferentAgentException) {
            return AssignmentCommentWriter.ANOTHER_ACTIVE
        } catch (_: DifferentPriorTaskException) {
            return AssignmentCommentWriter.ANOTHER_ACTIVE
        } catch (_: AgentNotRegisteredException) {
            return AssignmentCommentWriter.NO_AGENT
        } catch (_: AgentNotSuitableException) {
            return AssignmentCommentWriter.UNFIT_AGENT
        }
    }

    // GitHub를 읽는 사이에 사람이 설정을 껐거나 '분류만'으로 바꿨을 수 있다. 설정을 저장하는 쪽도 프로젝트를 잠근다.
    private fun requireOn(projectId: ProjectId, label: AdeLabel) {
        val mode: IssueFlowMode = issueFlowRepository.findPolicy(projectId).mode
        if (mode == IssueFlowMode.OFF || (label.by == null && mode != IssueFlowMode.AUTO)) throw NotNowException()
    }

    // PR이 없어졌거나 볼 수 없으면 앞에서 읽은 대로 한다.
    private fun refresh(id: TaskId) {
        try {
            pullRequestTracker.refresh(id)
        } catch (e: IllegalStateException) {
            rethrowIfInterrupted(e)
            log.warn("이슈의 열린 PR을 읽지 못했다. 앞에서 읽은 대로 한다: task={}, {}", id.value, e.toString())
        }
    }

    // 같은 라벨에 다시 알리지 않게 이유와 댓글을 함께 저장한다.
    private fun refuse(repository: RepositoryRef, issue: OpenIssue, label: AdeLabel, reason: String) = transactionTemplate.executeWithoutResult {
        if (!projectGate.lockReady(repository)) return@executeWithoutResult
        val now: Instant = Instant.now(clock)
        issueAssignmentRepository.append(assignmentOf(repository, issue, label, now, refusal = reason))
        replyRepository.append(Reply.of(repository, issue.number, assignmentCommentWriter.refused(reason), now))
    }

    private fun assignmentOf(
        repository: RepositoryRef, issue: OpenIssue, label: AdeLabel, now: Instant, grade: MergeGrade? = null, approved: ApprovedText? = null, taskId: TaskId? = null, refusal: String? = null,
    ) = IssueAssignment(AssignmentId.next(), repository, issue.number, label.at, label.by, grade, approved, taskId, refusal, now)

    // 지금은 시작하지 않는다. 이슈에 알릴 것은 없다.
    private class NotNowException : RuntimeException()

    // isHeld면 라벨을 떼어 그 작업을 취소할 수 있다.
    private class TextChangedException(val isHeld: Boolean) : RuntimeException()

    companion object {
        private val TRIAGE_WAIT: Duration = Duration.ofMinutes(10)

        private val BLOCKED_WAIT: Duration = Duration.ofMinutes(5)
    }
}
