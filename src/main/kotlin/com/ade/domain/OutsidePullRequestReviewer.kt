package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.RestorationRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 밖에서 연 PR(TaskKind.REVIEW)을 판정하고, 판정과 이유를 PR에 댓글로 단다. PullRequestTracker가 그 PR을 볼 때마다 부르고, 한 번에 한 걸음만 한다.
// CI를 통과한 변경마다 한 번 리뷰한다. 기준 branch를 합치기만 한 commit은 같은 변경이다. 같은 변경은 누가 "/ade"로 시켰거나, 병합하기 전에 새 의견이 달렸을 때만 다시 본다.
// 코드를 고치거나 실행하지 않는다. 고치는 것은 PR을 올린 쪽이다. 병합까지 맡았으면(OutsideReview.MERGE) 판정한 뒤의 일은 OutsidePullRequestMerger가 한다. 진행은 자동 병합과 같은 곳(AutoMergeState)에 적는다.
@Component
@ConditionalOnWorker
class OutsidePullRequestReviewer(
    private val autoMergeJudge: AutoMergeJudge,
    private val outsidePullRequestMerger: OutsidePullRequestMerger,
    private val mergeSender: MergeSender,
    private val baseMerges: BaseMerges,
    private val inquiryDesk: InquiryDesk,
    private val inquiryRepository: InquiryRepository,
    private val projectRepository: ProjectRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val pullRequestComments: PullRequestComments,
    private val verdictWriter: VerdictWriter,
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val fixStarter: FixStarter,
    private val requestPolicy: RequestPolicy,
    private val projectCatalog: ProjectCatalog,
    private val restorationRepository: RestorationRepository,
    private val replyRepository: ReplyRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 이 작업의 프로젝트가 밖에서 연 PR을 맡고 있는지.
    fun isOn(task: Task): Boolean = task.projectId?.let { autoMergeRepository.findPolicy(it).outside != OutsideReview.OFF } == true

    // 프로젝트의 기준 branch가 바뀌었으면 작업도 그것을 따르게 하고, 앞에서 한 판정은 쓰지 않게 한다. 바꾸는 것이 같은 commit이어도 다르기 때문이다. 다른 작업의 기준 branch는 접수한 뒤 바뀌지 않는다.
    // now는 방금 읽은 PR이다. 옛 기준 branch로 이미 병합했으면 그대로 둔다. 병합한 뒤의 CI는 거기서 돈다.
    fun followBase(task: Task, now: PullRequestSnapshot): Task {
        val repository: TargetRepository = projectCatalog.findReady().find { it.projectId == task.projectId } ?: return task
        if (task.baseBranch == repository.baseBranch || (now.state == PullRequestState.MERGED && now.baseBranch == task.baseBranch)) return task
        transactionTemplate.executeWithoutResult {
            taskRepository.changeBase(task.id, repository)
            withdrawQuestion(task.id)
            autoMergeRepository.forgetNotified(task.id)
        }
        log.info("밖에서 연 PR의 기준 branch가 바뀌었다: task={}, {} -> {}", task.id.value, task.baseBranch, repository.baseBranch)
        return taskReader.read(task.id)
    }

    // PR이 끝났거나 바뀌어, 병합할지 물은 것에 답하지 않아도 된다. 바꾸는 트랜잭션 안에서 부른다.
    fun withdrawQuestion(id: TaskId) = inquiryDesk.withdraw(InquirySubject.OfTask(id))

    // now는 방금 GitHub에서 읽은 열린 PR이고, 그 CI까지 저장한 뒤에 부른다.
    fun advance(id: TaskId, now: PullRequestSnapshot) {
        val task: Task = taskReader.read(id)
        val projectId: ProjectId = task.projectId ?: return
        val policy: AutoMergePolicy = autoMergeRepository.findPolicy(projectId)
        // 리뷰하는 중이면 끝난 뒤에 본다.
        if (policy.outside == OutsideReview.OFF || task.status !in RESTING) return
        val last: AutoMergeState? = autoMergeRepository.find(id)
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다.
        if (last?.status == AutoMergeStatus.MERGED) return
        val pullRequest: PullRequest = checkNotNull(pullRequestRepository.find(id))
        val earlierHeads: List<String> = findEarlierHeads(task, pullRequest.number, last, now.headCommit)
        // 다른 변경에 받은 답은 쓰지 않는다.
        val question: Inquiry? = last?.takeIf { it.headCommit == now.headCommit || it.headCommit in earlierHeads }?.inquiryId?.let { inquiryDesk.read(it) }
        val candidate = MergeCandidate(task, projectId, pullRequest, now, policy, last, earlierHeads, question)
        // 시킨 병합이 끝나는 중일 수 있다. 다른 것으로 바꾸지 않고 잠시 기다린다.
        if (mergeSender.isSent(candidate)) return
        (findUnready(candidate) ?: judge(candidate))?.let { save(candidate, it) }
    }

    // 마지막으로 본 commit에 기준 branch를 합치기만 했으면, 그때까지의 commit들이 지금과 같은 변경이다. 하나라도 다르면 새 변경이다.
    private fun findEarlierHeads(task: Task, number: Int, last: AutoMergeState?, head: String): List<String> = when {
        last == null -> emptyList()
        last.headCommit == head -> last.earlierHeads
        baseMerges.isOnlyBase(task, number, from = last.headCommit, to = head) -> last.earlierHeads + last.headCommit
        else -> emptyList()
    }

    // 아직 판정할 때가 아니면 그 까닭. 이미 읽은 것만으로 본다. GitHub의 PR에 그대로 보이는 것이라 댓글은 달지 않는다.
    private fun findUnready(candidate: MergeCandidate): OutsideStep? = with(candidate) {
        when {
            now.isDraft -> OutsideStep(AutoMergeStatus.RETURNED, "초안(draft) PR입니다. 준비가 끝나면(Ready for review) 봅니다.")
            now.baseBranch != task.baseBranch -> OutsideStep(AutoMergeStatus.RETURNED, "프로젝트의 기준 브랜치(`${task.baseBranch}`)로 보낸 PR만 봅니다. 이 PR은 `${now.baseBranch}`로 보냈습니다.")
            pullRequest.conflicted -> OutsideStep(AutoMergeStatus.RETURNED, "기준 브랜치와 충돌합니다. PR을 올린 쪽이 풀어 push하면 봅니다.")
            else -> when (pullRequest.ciStatus) {
                CiStatus.PASSED -> null
                CiStatus.RUNNING -> waitForCi(this, "CI가 끝나기를 기다립니다.")
                CiStatus.FAILED -> OutsideStep(AutoMergeStatus.RETURNED, "CI가 실패했습니다. PR을 올린 쪽이 고쳐 CI를 통과하면 봅니다.")
                CiStatus.STOPPED -> OutsideStep(AutoMergeStatus.HELD, "CI가 취소됐거나 사람의 승인을 기다립니다. GitHub에서 그 실행을 다시 돌리거나(Re-run) 승인해 통과하면 봅니다.")
                // CI가 없는 저장소의 PR도 코드는 볼 수 있다.
                null -> if (headSince?.isBefore(Instant.now(clock).minus(CI_START_LIMIT)) == true) null else waitForCi(this, "CI가 시작되기를 기다립니다. 30분이 지나도 시작하지 않으면 CI 없이 봅니다.")
            }
        }
    }

    // 기준 branch를 합치고 CI를 기다리는 사이에 다른 PR이 먼저 병합되지 않게 자리를 지킨다. 새 commit이면 다시 리뷰해야 하므로 내준다.
    private fun waitForCi(candidate: MergeCandidate, reason: String): OutsideStep = with(candidate) {
        val wasFirst: Boolean = policy.outside == OutsideReview.MERGE && last?.status == AutoMergeStatus.ACTIVE && (last.headCommit == head || last.headCommit in earlierHeads)
        OutsideStep(if (wasFirst) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, reason)
    }

    // 바꿀 것이 없으면 null이다.
    private fun judge(candidate: MergeCandidate): OutsideStep? {
        if (isUnchanged(candidate)) return null
        val fixes: List<TaskFix> = taskFixReader.findAll(candidate.task.id)
        // 이 변경을 리뷰하려 한 것. 그만둔 것(DROPPED)은 하지 않은 것이다.
        val seen: List<TaskFix> = fixes.filter { it.cause is FixCause.MergeReview && (it.headCommit == candidate.head || it.headCommit in candidate.earlierHeads) && it.result != FixResult.DROPPED }
        // 그 가운데 지금의 기준 branch와 견준 것. 다른 branch와 견준 뒤에 되돌아왔으면 그전의 것도 쓰지 않는다. 그사이 기준 branch도 바뀌었고, PR의 마지막 댓글은 다른 판정이다.
        val tried: List<TaskFix> = seen.takeLastWhile { (it.cause as FixCause.MergeReview).isAgainst(candidate.task) }
        val last: TaskFix? = tried.lastOrNull()
        val talk: List<Remark> by lazy { readTalk(candidate) }
        // 처음 보는 변경이면 바로 리뷰한다. 리뷰했거나, 리뷰하지 못한다고 알린 뒤에 시킨 것만 찾는다.
        // 백업에서 되살리기 전에 시킨 것은 이미 했는지 알 수 없어 듣지 않는다.
        val asked: Instant? = (seen.lastOrNull()?.createdAt ?: candidate.headSince?.takeIf { candidate.last?.notified != null })?.let { maxOf(it, restorationRepository.findLast() ?: it) }
        val request: Remark? = asked?.let { since -> talk.filter { it.isRequest && it.writtenAt.isAfter(since) }.let { requests -> requests.lastOrNull { requestPolicy.accepts(it.author) } ?: requests.lastOrNull() } }
        // 운영자가 다시 시켰으면 쓴 금액을 새로 센다. 다른 사람이나 PR을 올린 쪽의 말만으로는 상한을 늘리지 않는다. 올린 쪽은 AI일 수도 있다.
        if (request != null && requestPolicy.accepts(request.author)) restartBudget(candidate.task)
        // 판정만 하기로 바꿨으면 전에 받은 답을 따르지 않는다.
        val answer: InquiryAnswer? = candidate.question?.answer?.takeIf { candidate.policy.outside == OutsideReview.MERGE }
        // 병합하기로 정한 뒤에 달린 의견이 있으면, 그것을 보고 다시 리뷰한다.
        fun proceed(approvedAt: Instant, decision: Inquiry?): OutsideStep? = when {
            talk.none { it.writtenAt.isAfter(approvedAt) && !(candidate.now.isByBot && it.author.login == candidate.now.author) } -> outsidePullRequestMerger.merge(candidate, last, decision)
            seen.size < MAX_REVIEWS -> start(candidate, fixes)
            else -> outsidePullRequestMerger.ask(candidate, "같은 코드를 ${seen.size}번 리뷰했는데 새 의견이 또 달렸습니다.", last)
        }
        // 이 변경을 통과시킨 리뷰. 깊은 리뷰를 끝내지 못했으면 그 앞의 첫 리뷰다. 등급을 매기기 전의 통과는 다시 리뷰한다.
        val passed: TaskFix? = (if (last?.isDeepReview == true && last.isReviewUnfinished) tried.lastOrNull { it.result == FixResult.APPROVED } else last)?.takeIf { it.result == FixResult.APPROVED && it.grade != null }
        return when {
            request != null -> start(candidate, fixes)
            answer?.text == VerdictWriter.MERGE -> proceed(answer.answeredAt, candidate.question)
            answer?.text?.startsWith(VerdictWriter.DECLINE) == true -> OutsideStep(AutoMergeStatus.RETURNED, "최종 결정권자(`${answer.by ?: candidate.question.decider}`)가 병합하지 않기로 했습니다. 새 커밋을 push하면 다시 봅니다.", "declined ${candidate.question.id.value}")
            answer != null -> {
                // 화면이나 PR에서 운영자가 답했으면 "/ade"로 시킨 것과 같다.
                if (projectRepository.findMembers(candidate.projectId).any { it.equals(answer.by, ignoreCase = true) }) restartBudget(candidate.task)
                start(candidate, fixes)
            }
            last == null || (last.result == FixResult.APPROVED && passed == null) -> start(candidate, fixes)
            // 알린 것이 아니어도 적는다. 그래야 PR이 그대로인 동안 댓글을 다시 읽지 않는다.
            last.result == null -> OutsideStep(AutoMergeStatus.HELD, "리뷰를 취소했습니다. 다시 하려면 PR에 `/ade`로 시작하는 댓글을 씁니다.", noticeOf(last))
            mayRepeat(tried) -> if (last.finishedAt?.isBefore(Instant.now(clock).minus(REVIEW_AGAIN_DELAY)) == true) start(candidate, fixes, (last.cause as FixCause.MergeReview).deepFor) else OutsideStep(AutoMergeStatus.WAITING, "리뷰를 끝내지 못했습니다. 잠시 뒤 한 번 더 합니다.")
            last.result == FixResult.RETURNED -> OutsideStep(AutoMergeStatus.RETURNED, "고칠 것이 있다고 판정했습니다. PR을 올린 쪽이 고쳐 push하면 다시 봅니다.", noticeOf(last), verdictWriter.returned(candidate, last))
            passed != null -> approve(candidate, fixes, last, passed) { proceed(passed.createdAt, decision = null) }
            candidate.policy.outside == OutsideReview.REVIEW -> report(candidate, last)
            else -> outsidePullRequestMerger.ask(candidate, if (last.isReviewUnfinished) "리뷰를 끝내지 못했습니다." else "리뷰한 에이전트가 사람이 정해야 한다고 했습니다.", last)
        }
    }

    // 알리거나 물은 뒤에는 무언가 바뀌었을 때만 다시 읽는다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(candidate: MergeCandidate): Boolean = with(candidate) {
        last?.notified != null && last.status in SETTLED && last.headCommit == head && last.policyVersion == policy.version && question?.answer?.answeredAt?.isAfter(last.updatedAt) != true &&
            !now.updatedAt.isAfter(last.updatedAt) && last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))
    }

    // PR에서 오간 말. 저장소에 권한이 있는 사람과 PR을 올린 쪽의 것만 본다. 올린 쪽은 저장소에 쓸 수 있는 bot일 수도 있어 이름으로 가린다. 물은 것의 답은 뺀다.
    // 질문은 댓글을 읽은 뒤에 읽는다(InquiryRemark).
    private fun readTalk(candidate: MergeCandidate): List<Remark> = with(candidate) {
        val remarks: List<Remark> = pullRequestComments.findAll(repository, number).filter { !it.isFromServer && (it.author.trusted || it.author.login == now.author) }
        val inquiries: List<Inquiry> = inquiryRepository.findAll(repository, number)
        remarks.filter { InquiryRemark.of(it, inquiries) == null }
    }

    private fun restartBudget(task: Task) = transactionTemplate.executeWithoutResult { taskRepository.restartBudget(task.id) }

    // agent가 답하지 않은 것처럼 commit의 잘못이 아닐 수 있는 것만 한 번 더 한다. 첫 리뷰와 깊은 리뷰는 따로 센다.
    private fun mayRepeat(tried: List<TaskFix>): Boolean = tried.count { it.isReviewUnfinished && it.isDeepReview == tried.last().isDeepReview } == 1 && tried.last().isReviewRepeatable

    // deepFor가 있으면 깊은 리뷰다.
    private fun start(candidate: MergeCandidate, fixes: List<TaskFix>, deepFor: String? = null): OutsideStep = with(candidate) {
        val files: List<ChangedFile> = pullRequests.findFiles(repository, number)
        if (files.isEmpty()) return OutsideStep(AutoMergeStatus.RETURNED, "바뀐 파일이 없습니다.", "$change empty")
        if (AutoMergeRules.isTooLong(files)) return holdUnread(this, "${AutoMergeRules.TOO_LONG} 나누어 올리면 봅니다.")
        // 에이전트가 없거나 쓸 금액이 남지 않았다.
        autoMergeJudge.findReviewerProblem(this, fixes)?.let { return holdUnread(this, "${it.reason} ADE를 운영하는 사람이 PR에 `/ade`로 시작하는 댓글을 쓰면 다시 합니다.") }
        val reviewer: String = checkNotNull(policy.reviewer)
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer, task.baseBranch, deepFor))) return OutsideStep(AutoMergeStatus.WAITING, "곧 리뷰를 시작합니다.")
        OutsideStep(AutoMergeStatus.WAITING, if (deepFor == null) "$reviewer 에이전트가 리뷰합니다." else "$deepFor $reviewer 에이전트가 한 번 더 깊이 리뷰합니다.", forgetsQuestion = true)
    }

    // 리뷰를 시작하지 못했다.
    private fun holdUnread(candidate: MergeCandidate, reason: String): OutsideStep = with(candidate) {
        when {
            policy.outside == OutsideReview.REVIEW -> OutsideStep(AutoMergeStatus.HELD, reason, "$change $reason".take(MAX_NOTICE_LENGTH), verdictWriter.unread(reason))
            // 글로 답해 다시 리뷰하려던 것이다. 같은 것을 되풀이해 묻지 않는다.
            question?.answer != null -> "${question.id.label}의 답을 받았지만 다시 리뷰하지 못합니다. $reason".let { OutsideStep(AutoMergeStatus.HELD, it, "$change $it".take(MAX_NOTICE_LENGTH), verdictWriter.unread(it)) }
            else -> outsidePullRequestMerger.ask(this, reason, review = null)
        }
    }

    // 판정만 하기로 한 PR을 리뷰어가 통과시키지 않았다.
    private fun report(candidate: MergeCandidate, review: TaskFix): OutsideStep = when {
        review.isReviewUnfinished -> OutsideStep(AutoMergeStatus.HELD, "리뷰를 끝내지 못했습니다.", noticeOf(review), verdictWriter.unfinished(review))
        else -> OutsideStep(AutoMergeStatus.HELD, "사람이 정해야 한다고 판정했습니다.", noticeOf(review), verdictWriter.held(candidate, review))
    }

    // 리뷰어가 통과시켰다. 사람이 정할 것이면 묻고, 크기 같은 규칙에만 걸렸으면 깊은 리뷰를 한 번 더 한다. 걸린 것이 없으면 판정을 알린 다음에 병합한다. 알린 뒤에 다른 사람이 멈추게 할 틈이 있다.
    // passed는 통과시킨 리뷰고, last는 이 변경의 마지막 리뷰다. 깊은 리뷰를 끝내지 못했을 때만 다르다.
    private fun approve(candidate: MergeCandidate, fixes: List<TaskFix>, last: TaskFix, passed: TaskFix, proceed: () -> OutsideStep?): OutsideStep? {
        val files: List<ChangedFile> = autoMergeJudge.findFiles(candidate)
        val doubt: String? = autoMergeJudge.findDoubt(candidate, files)
        // 깊은 리뷰로 풀리지 않는 것이 있으면 깊은 리뷰를 하지 않는다. 어떻게 답하든 사람에게 간다.
        val forPerson: List<String> = listOfNotNull(AutoMergeRules(candidate.policy).findBlocker(files), autoMergeJudge.findGradeProblem(candidate.task, passed), "CI가 돌지 않습니다.".takeIf { candidate.pullRequest.ciStatus == null })
        val needsDeep: Boolean = doubt != null && !passed.isDeepReview && forPerson.isEmpty()
        val deepProblem: String? = when {
            !needsDeep -> null
            last.isReviewUnfinished -> "깊은 리뷰를 끝내지 못했습니다."
            else -> autoMergeJudge.findReviewerProblem(candidate, fixes)?.let { "깊은 리뷰를 하지 못했습니다. ${it.reason}" }
        }
        if (needsDeep && deepProblem == null) return start(candidate, fixes, doubt)
        val problems: List<String> = forPerson + listOfNotNull(deepProblem)
        val problem: String? = if (problems.isEmpty()) null else (listOfNotNull(doubt) + problems).joinToString(" ")
        val notice = "${noticeOf(last)} merge"
        return when {
            candidate.policy.outside == OutsideReview.REVIEW -> OutsideStep(AutoMergeStatus.HELD, "병합해도 된다고 판정했습니다. 병합은 사람이 합니다.", noticeOf(last), verdictWriter.approved(candidate, passed, problem))
            problem != null -> outsidePullRequestMerger.ask(candidate, problem, passed)
            !isAnnounced(candidate, notice) -> OutsideStep(AutoMergeStatus.WAITING, AutoMergeState.MERGE_SOON, notice, verdictWriter.approvedToMerge(candidate, passed, files), forgetsQuestion = true)
            else -> proceed()
        }
    }

    // 번호만으로는 모자란다. 백업에서 되살리면 번호가 되감겨, 다른 리뷰의 판정을 이미 단 것으로 본다.
    private fun noticeOf(review: TaskFix): String = "review ${review.number} ${review.createdAt}"

    // CI를 다시 돌리면 알린 것(AutoMergeState.notified)이 지워졌다가 같은 것으로 돌아온다. 그때 또 달지 않게 단 댓글을 찾는다.
    private fun isAnnounced(candidate: MergeCandidate, notice: String): Boolean = replyRepository.find(Reply.idFor(keyOf(candidate, notice))) != null

    private fun keyOf(candidate: MergeCandidate, notice: String): String = "verdict:${candidate.task.id.value}:$notice"

    private fun save(candidate: MergeCandidate, step: OutsideStep) = with(candidate) {
        if (last?.status != step.status || last.reason != step.reason) log.info("밖에서 연 PR: task={}, pr={}, {}, {}", task.id.value, number, step.status, step.reason)
        transactionTemplate.executeWithoutResult {
            // 보는 사이에 맡을 일을 바꿨다. 그때 거둔 질문을 다시 묻지 않게, 바꾸는 쪽(AutoMergeWriter, MergeWatcher)처럼 프로젝트를 먼저 잠근다.
            projectRepository.lock(projectId)
            if (autoMergeRepository.findPolicy(projectId).outside != policy.outside) return@executeWithoutResult
            // 올린 쪽이 고쳐야 하는 PR이면 지금의 코드를 병합할지 묻지 않는다. 이미 받은 답은 CI를 다시 돌려 통과했을 때 쓴다.
            val kept: Inquiry? = question?.takeUnless { policy.outside != OutsideReview.MERGE || step.forgetsQuestion || step.question != null || (it.isOpen && step.status == AutoMergeStatus.RETURNED) }
            if (kept == null && last?.inquiryId != null) withdrawQuestion(task.id)
            val current: Inquiry? = step.question?.let { inquiryDesk.ask(it) } ?: kept
            mergeSender.save(this, step.status, step.reason, step.notice, current?.id)
            if (step.comment != null && step.notice != null) replyRepository.appendIfAbsent(Reply.once(keyOf(this, step.notice), repository, number, step.comment, Instant.now(clock)))
        }
    }

    companion object {
        // 리뷰를 시작할 수 있는 상태. 취소한 뒤에도 새 commit이나 "/ade"는 본다.
        private val RESTING: Set<TaskStatus> = setOf(TaskStatus.PR_OPENED, TaskStatus.CANCELED, TaskStatus.FAILED)

        // 사람이나 PR을 올린 쪽을 기다리는 상태. 나머지는 ADE가 이어서 할 것이 있어 볼 때마다 움직인다.
        private val SETTLED: Set<AutoMergeStatus> = setOf(AutoMergeStatus.HELD, AutoMergeStatus.RETURNED)

        // 같은 변경을 이만큼 리뷰했으면 새 의견이 달려도 다시 리뷰하지 않고 묻는다. 댓글에 저절로 답하는 agent와 끝없이 주고받지 않게 한다.
        private const val MAX_REVIEWS = 5
        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
        private val REVIEW_AGAIN_DELAY: Duration = Duration.ofMinutes(5)
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)
        private const val MAX_NOTICE_LENGTH = 600
    }
}
