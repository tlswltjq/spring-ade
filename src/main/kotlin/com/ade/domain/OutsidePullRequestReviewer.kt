package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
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
// CI를 통과한 변경마다 한 번 리뷰하고, 크기 같은 규칙에 걸렸으면 깊은 리뷰를 한 번 더 한다. 기준 branch를 합치기만 한 commit은 같은 변경이다. 같은 변경은 누가 "/ade"로 시켰거나, 병합하기 전에 새 의견이 달렸거나, 그 뒤의 다른 commit이 통과하지 못했을 때만 다시 본다.
// 코드를 고치거나 실행하지 않는다. 고치는 것은 PR을 올린 쪽이다. 병합까지 맡았으면(OutsideReview.MERGE) 판정한 뒤의 일은 OutsidePullRequestMerger가 한다. 진행은 자동 병합과 같은 곳(AutoMergeState)에 적는다.
@Component
@ConditionalOnWorker
class OutsidePullRequestReviewer(
    private val autoMergeJudge: AutoMergeJudge,
    private val outsidePullRequestMerger: OutsidePullRequestMerger,
    private val mergeSender: MergeSender,
    private val baseMerges: BaseMerges,
    private val inquiryDesk: InquiryDesk,
    private val projectRepository: ProjectRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val pullRequests: PullRequests,
    private val outsideTalkReader: OutsideTalkReader,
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

    // PR이 끝났다. 병합할지 물은 것이 남아 있으면 거둔다. 끝난 것을 저장하는 트랜잭션 안에서 부른다.
    fun finish(id: TaskId, state: PullRequestState) {
        withdrawQuestion(id)
        if (state == PullRequestState.CLOSED) autoMergeRepository.markClosed(id, Instant.now(clock))
    }

    // PR이 끝났거나 바뀌어, 병합할지 물은 것에 답하지 않아도 된다. 바꾸는 트랜잭션 안에서 부른다.
    private fun withdrawQuestion(id: TaskId) = inquiryDesk.withdraw(InquirySubject.OfTask(id))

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
        val earlierHeads: List<String>? = last?.let { findEarlierHeads(task, pullRequest.number, it, now.headCommit) }
        // 다른 변경을 두고 물은 것과 받은 답은 쓰지 않는다.
        val question: Inquiry? = last?.inquiryId?.takeIf { earlierHeads != null }?.let { inquiryDesk.read(it) }
        val candidate = MergeCandidate(task, projectId, pullRequest, now, policy, last, earlierHeads.orEmpty(), question)
        // 시킨 병합이 끝나는 중일 수 있다. 다른 것으로 바꾸지 않고 잠시 기다린다.
        if (mergeSender.isSent(candidate)) return
        (findUnready(candidate) ?: judge(candidate))?.let { save(candidate, it) }
    }

    // 마지막으로 본 commit에 기준 branch를 합치기만 했거나 그것을 되돌렸으면, 그때까지의 commit들이 지금과 같은 변경이다. 하나라도 다르면 새 변경이고, null이다.
    private fun findEarlierHeads(task: Task, number: Int, last: AutoMergeState, head: String): List<String>? = when {
        last.headCommit == head -> last.earlierHeads
        head in last.earlierHeads || baseMerges.isOnlyBase(task, number, from = last.headCommit, to = head) -> last.earlierHeads + last.headCommit - head
        else -> null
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
        val reviews = OutsideReviews(candidate, fixes)
        val last: TaskFix? = reviews.last
        val talk: OutsideTalk = outsideTalkReader.read(candidate)
        val answer: InquiryAnswer? = findAnswer(candidate)
        val decision: MergeDecision? = answer?.let { MergeDecision.of(it) }
        val request: Remark? = findRequest(candidate, reviews, talk, talk.answeredAt.takeIf { answer != null }, isDeclined = decision == MergeDecision.DECLINE)
        // 운영자가 다시 시켰으면 쓴 금액을 새로 센다. 다른 사람이나 PR을 올린 쪽의 말만으로는 상한을 늘리지 않는다. 올린 쪽은 AI일 수도 있다.
        if (request != null && requestPolicy.accepts(request.author)) restartBudget(candidate.task)
        return when {
            answer != null && talk.isAnswerChanged -> outsidePullRequestMerger.ask(candidate, "${answer.by}가 ${candidate.question?.id?.label}에 답한 뒤 다른 답을 또 적었습니다. 처음 온 답만 받으므로 다시 묻습니다.", last)
            request != null -> if (reviews.isExhausted && !talk.isDecisive(request)) holdUnread(candidate, reviews.exhaustion) else start(candidate, fixes, keepsQuestion = !talk.isDecisive(request))
            decision == MergeDecision.DECLINE -> OutsideStep(AutoMergeStatus.RETURNED, "${answer.by ?: "최종 결정권자"}가 병합하지 않기로 했습니다. 새 커밋을 push하면 다시 보고, 병합할지 또 묻습니다.", "declined ${candidate.question?.id?.value}")
            decision == MergeDecision.REVIEW -> {
                // 화면이나 PR에서 운영자가 답했으면 "/ade"로 시킨 것과 같다.
                if (projectRepository.findMembers(candidate.projectId).any { it.equals(answer.by, ignoreCase = true) }) restartBudget(candidate.task)
                start(candidate, fixes)
            }
            // 답한 뒤에 다시 리뷰했으면 아래에서 그 리뷰를 본다. 답할 때 하고 있던 리뷰에서 고칠 것이 나왔어도 그렇다.
            decision == MergeDecision.MERGE && last?.let { it.createdAt.isAfter(answer.answeredAt) || (it.result == FixResult.RETURNED && it.finishedAt?.isAfter(answer.answeredAt) == true) } != true -> proceed(candidate, reviews, talk, checkNotNull(talk.answeredAt), candidate.question)
            last == null || reviews.isOutdated -> if (reviews.isExhausted) holdUnread(candidate, reviews.exhaustion) else start(candidate, fixes)
            // 알린 것이 아니어도 적는다. 그래야 PR이 그대로인 동안 댓글을 다시 읽지 않는다.
            last.result == null -> OutsideStep(AutoMergeStatus.HELD, "리뷰를 취소했습니다. 다시 하려면 PR에 `/ade`로 시작하는 댓글을 씁니다.", noticeOf(last))
            reviews.mayRepeat -> if (last.finishedAt?.isBefore(Instant.now(clock).minus(REVIEW_AGAIN_DELAY)) == true) start(candidate, fixes, deepFor = (last.cause as FixCause.MergeReview).deepFor) else OutsideStep(AutoMergeStatus.WAITING, "리뷰를 끝내지 못했습니다. 잠시 뒤 한 번 더 합니다.")
            last.result == FixResult.RETURNED -> OutsideStep(AutoMergeStatus.RETURNED, "고칠 것이 있다고 판정했습니다. PR을 올린 쪽이 고쳐 push하면 다시 봅니다.", noticeOf(last), verdictWriter.returned(candidate, last))
            reviews.passed != null -> approve(candidate, reviews, talk, last, reviews.passed, candidate.question.takeIf { decision == MergeDecision.MERGE })
            candidate.policy.outside == OutsideReview.REVIEW -> report(candidate, last)
            else -> outsidePullRequestMerger.ask(candidate, if (last.isReviewUnfinished) "리뷰를 끝내지 못했습니다." else "리뷰한 에이전트가 사람이 정해야 한다고 했습니다.", last)
        }
    }

    // 알리거나 물은 뒤와 차례를 기다릴 때는 무언가 바뀌었을 때만 다시 읽는다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(candidate: MergeCandidate): Boolean = with(candidate) {
        if (last == null || last.headCommit != head || last.policyVersion != policy.version || now.updatedAt.isAfter(last.updatedAt) || !last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))) return false
        if (question?.answer?.answeredAt?.isAfter(last.updatedAt) == true) return false
        (last.notified != null && last.status in SETTLED) || (last.status == AutoMergeStatus.WAITING && last.reason == AutoMergeState.MERGE_NEXT && autoMergeRepository.hasOtherActive(projectId, task.id))
    }

    // 지금의 변경을 두고 받은 답. 판정만 하기로 바꿨거나, 답한 뒤에 PR을 닫았다가 다시 열었으면 따르지 않는다.
    private fun findAnswer(candidate: MergeCandidate): InquiryAnswer? =
        candidate.question?.answer?.takeIf { candidate.policy.outside == OutsideReview.MERGE && candidate.last?.closedAt?.isAfter(it.answeredAt) != true }

    // 처음 보는 변경이면 바로 리뷰한다. 리뷰했거나, 리뷰하지 못한다고 알렸거나, 답을 받은 뒤에 시킨 것만 찾는다.
    // 병합하지 않는다고 답한 변경은 운영자나 최종 결정권자가 시켰을 때만 다시 본다.
    private fun findRequest(candidate: MergeCandidate, reviews: OutsideReviews, talk: OutsideTalk, answeredAt: Instant?, isDeclined: Boolean): Remark? {
        val seenAt: Instant = reviews.lastSeenAt ?: candidate.headSince?.takeIf { candidate.last?.notified != null } ?: return null
        // 백업에서 되살리기 전에 시킨 것은 이미 했는지 알 수 없어 듣지 않는다.
        val since: Instant = listOfNotNull(seenAt, answeredAt, restorationRepository.findLast()).max()
        return talk.findRequest(since)?.takeIf { !isDeclined || talk.isDecisive(it) }
    }

    // 병합하기로 정한 뒤에 달린 의견이 있으면 그것을 보고 다시 리뷰한다. 없으면 병합한다. decision은 병합한다고 답한 질문이다.
    private fun proceed(candidate: MergeCandidate, reviews: OutsideReviews, talk: OutsideTalk, approvedAt: Instant, decision: Inquiry?): OutsideStep? = when {
        // CI를 통과했다고 물은 것이면, CI가 없는 commit을 병합해도 된다는 답이 아니다.
        candidate.pullRequest.ciStatus == null && decision != null && !verdictWriter.isAskedWithoutCi(decision) -> outsidePullRequestMerger.ask(candidate, "답을 받은 뒤의 커밋에는 CI가 돌지 않았습니다.", reviews.last)
        // 앞에서 확인한 뒤에 기준 branch를 되돌렸으면, 합쳐진 것이 더는 기준 branch의 코드가 아니다.
        candidate.earlierHeads.isNotEmpty() && !isStillSame(candidate, reviews.last) -> start(with(candidate) { MergeCandidate(task, projectId, pullRequest, now, policy, last) }, reviews.fixes)
        talk.remarks.none { it.writtenAt.isAfter(approvedAt) && !(candidate.now.isByBot && it.author.login == candidate.now.author) } -> outsidePullRequestMerger.merge(candidate, reviews.last, decision)
        // 병합한다는 답은 남긴다. 리뷰가 통과하면 다시 묻지 않는다.
        !reviews.isExhausted -> start(candidate, reviews.fixes, keepsQuestion = decision != null)
        else -> outsidePullRequestMerger.ask(candidate, "새 의견이 또 달렸습니다. ${reviews.exhaustion}", reviews.last)
    }

    private fun isStillSame(candidate: MergeCandidate, review: TaskFix?): Boolean = with(candidate) {
        val from: String = review?.headCommit ?: change
        // 합친 것을 되돌렸으면 거꾸로다.
        from == head || baseMerges.isOnlyBase(task, number, from, to = head) || baseMerges.isOnlyBase(task, number, from = head, to = from)
    }

    private fun restartBudget(task: Task) = transactionTemplate.executeWithoutResult { taskRepository.restartBudget(task.id) }

    // keepsQuestion이면 물은 것을 거두지 않는다. PR을 올린 쪽이 거듭 시킬 때마다 결정권자를 새로 부르지 않게 하고, 받은 답도 지킨다. deepFor가 있으면 깊은 리뷰다.
    private fun start(candidate: MergeCandidate, fixes: List<TaskFix>, keepsQuestion: Boolean = false, deepFor: String? = null): OutsideStep = with(candidate) {
        val files: List<ChangedFile> = findFiles(this)
        if (files.isEmpty()) return OutsideStep(AutoMergeStatus.RETURNED, "바뀐 파일이 없습니다.", "$change empty")
        if (AutoMergeRules.isTooLong(files)) return holdUnread(this, "${AutoMergeRules.TOO_LONG} 나누어 올리면 봅니다.")
        // 에이전트가 없거나 쓸 금액이 남지 않았다.
        autoMergeJudge.findReviewerProblem(this, fixes)?.let { return holdUnread(this, "${it.reason} ADE를 운영하는 사람이 PR에 `/ade`로 시작하는 댓글을 쓰면 다시 합니다.") }
        val reviewer: String = checkNotNull(policy.reviewer)
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer, task.baseBranch, deepFor))) return OutsideStep(AutoMergeStatus.WAITING, "곧 리뷰를 시작합니다.")
        OutsideStep(AutoMergeStatus.WAITING, if (deepFor == null) "$reviewer 에이전트가 리뷰합니다." else "$reviewer 에이전트가 한 번 더 깊이 리뷰합니다. $deepFor", forgetsQuestion = !keepsQuestion)
    }

    // 리뷰를 시작하지 못했다.
    private fun holdUnread(candidate: MergeCandidate, reason: String): OutsideStep = with(candidate) {
        when {
            policy.outside == OutsideReview.REVIEW -> OutsideStep(AutoMergeStatus.HELD, reason, "$change $reason".cutTo(MAX_NOTICE_LENGTH), verdictWriter.unread(reason))
            // 글로 답해 다시 리뷰하려던 것이다. 또 글로 답하면 같은 데서 막힌다.
            question?.answer != null -> outsidePullRequestMerger.ask(this, "${question.id.label}의 답을 받았지만 다시 리뷰하지 못했습니다. 지금은 글로 답해도 이어 갈 수 없으니 1번이나 2번으로 답해 주세요. $reason", review = null)
            else -> outsidePullRequestMerger.ask(this, reason, review = null)
        }
    }

    // 판정만 하기로 한 PR을 리뷰어가 통과시키지 않았다.
    private fun report(candidate: MergeCandidate, review: TaskFix): OutsideStep = when {
        review.isReviewUnfinished -> OutsideStep(AutoMergeStatus.HELD, "리뷰를 끝내지 못했습니다.", noticeOf(review), verdictWriter.unfinished(review))
        else -> OutsideStep(AutoMergeStatus.HELD, "사람이 정해야 한다고 판정했습니다.", noticeOf(review), verdictWriter.held(candidate, review))
    }

    // 리뷰어가 통과시켰다. 사람이 정할 것이 남았으면 묻고, 크기 같은 규칙에만 걸렸으면 깊은 리뷰를 한 번 더 한다. 걸린 것이 없으면 판정을 알린 다음에 병합한다. 알린 뒤에 다른 사람이 멈추게 할 틈이 있다.
    // passed는 통과시킨 리뷰고, last는 이 변경의 마지막 리뷰다. 깊은 리뷰를 끝내지 못했을 때만 다르다. decision은 이 리뷰 전에 병합한다고 답한 질문이다. 규칙과 등급 때문에 물은 것은 이미 정했다.
    private fun approve(candidate: MergeCandidate, reviews: OutsideReviews, talk: OutsideTalk, last: TaskFix, passed: TaskFix, decision: Inquiry?): OutsideStep? {
        val isReportOnly: Boolean = candidate.policy.outside == OutsideReview.REVIEW
        // 물은 뒤에 저절로 풀려 보여도 부른 사람의 답을 기다린다. 규칙을 바꿨으면 다시 본다.
        val isWaiting: Boolean = !isReportOnly && candidate.question?.isOpen == true && candidate.last?.policyVersion == candidate.policy.version
        val files: List<ChangedFile> = findFiles(candidate)
        val doubt: String? = if (decision == null) autoMergeJudge.findDoubt(candidate, reviews.fixes, files) else null
        // 이런 것이 있으면 깊은 리뷰를 하지 않는다. 그 결과가 어떻든 사람에게 간다.
        val forPerson: List<String> = listOfNotNull(if (isReportOnly) null else findUndecided(candidate, reviews, talk, passed)) + if (decision == null) findRuleProblems(candidate, passed, files) else emptyList()
        val needsDeep: Boolean = doubt != null && !passed.isDeepReview && forPerson.isEmpty()
        val deepProblem: String? = when {
            !needsDeep -> null
            last.isReviewUnfinished -> "깊은 리뷰를 끝내지 못했습니다."
            else -> autoMergeJudge.findReviewerProblem(candidate, reviews.fixes)?.let { "깊은 리뷰를 하지 못했습니다. ${it.reason}" }
        }
        if (needsDeep && deepProblem == null && !isWaiting) return start(candidate, reviews.fixes, deepFor = doubt)
        val problems: List<String> = (forPerson + listOfNotNull(deepProblem)).ifEmpty { listOfNotNull("앞에서 사람에게 넘긴 PR입니다.".takeIf { isWaiting }) }
        // 길면 뒤가 잘린다. 사람이 정할 것을 앞에 둔다.
        val problem: String? = if (problems.isEmpty()) null else (problems + listOfNotNull(doubt)).joinToString(" ")
        val notice = "${noticeOf(last)} merge"
        val announced: Reply? = findReply(candidate, notice)
        return when {
            isReportOnly -> OutsideStep(AutoMergeStatus.HELD, "병합해도 된다고 판정했습니다. 병합은 사람이 합니다.", noticeOf(last), verdictWriter.approved(candidate, passed, problem))
            problem != null -> outsidePullRequestMerger.ask(candidate, problem, passed)
            decision != null || announced?.sentAt != null -> proceed(candidate, reviews, talk, passed.createdAt, decision)
            announced?.isGivenUp(Instant.now(clock)) == true -> OutsideStep(AutoMergeStatus.HELD, "병합해도 된다고 판정했지만 PR에 댓글을 달지 못해 병합하지 않습니다. 다시 하려면 PR에 `/ade`로 시작하는 댓글을 씁니다.", notice)
            else -> OutsideStep(AutoMergeStatus.WAITING, AutoMergeState.MERGE_SOON, notice, verdictWriter.approvedToMerge(candidate, passed, files), forgetsQuestion = true)
        }
    }

    // 깊은 리뷰로 풀리지 않는 규칙과 등급.
    private fun findRuleProblems(candidate: MergeCandidate, passed: TaskFix, files: List<ChangedFile>): List<String> =
        listOfNotNull(AutoMergeRules(candidate.policy).findBlocker(files), autoMergeJudge.findGradeProblem(candidate.task, passed), "CI가 돌지 않습니다.".takeIf { candidate.pullRequest.ciStatus == null })

    // 리뷰어가 통과시켰어도 사람이 정해야 하는 까닭. PR을 올린 쪽의 말을 보고 통과시켰을 수 있어, 사람이 한 말로만 풀린다. passed가 등급이 높아 넘긴 것이면 그 까닭은 findRuleProblems가 준다.
    private fun findUndecided(candidate: MergeCandidate, reviews: OutsideReviews, talk: OutsideTalk, passed: TaskFix): String? = with(candidate) {
        fun isDecidedAfter(time: Instant): Boolean = talk.decidedAt?.isAfter(time) == true
        when {
            reviews.lastHeld?.takeIf { it.number != passed.number }?.let { isDecidedAfter(it.createdAt) } == false -> "앞의 리뷰가 사람에게 넘긴 것을 아직 정하지 않았습니다."
            talk.isDeclined -> "앞에서 최종 결정권자가 병합하지 않기로 한 PR입니다."
            last?.closedAt?.let { isDecidedAfter(it) } == false -> "닫았다가 다시 연 PR입니다."
            else -> null
        }
    }

    // 지금의 commit에서 바뀐 것. 읽는 사이에 PR에 새 commit이 더해져도 섞이지 않는다.
    private fun findFiles(candidate: MergeCandidate): List<ChangedFile> = with(candidate) { pullRequests.findChanges(repository, task.baseBranch, head) }

    // 번호만으로는 모자란다. 백업에서 되살리면 번호가 되감겨, 다른 리뷰의 판정을 이미 단 것으로 본다.
    private fun noticeOf(review: TaskFix): String = "review ${review.number} ${review.createdAt}"

    // 그것을 알린 댓글. CI를 다시 돌리면 알린 것(AutoMergeState.notified)이 지워졌다가 같은 것으로 돌아온다. 그때 또 달지 않게 댓글로 찾는다.
    private fun findReply(candidate: MergeCandidate, notice: String): Reply? = replyRepository.find(Reply.idFor(keyOf(candidate, notice)))

    private fun keyOf(candidate: MergeCandidate, notice: String): String = "verdict:${candidate.task.id.value}:$notice"

    private fun save(candidate: MergeCandidate, step: OutsideStep) = with(candidate) {
        if (last?.status != step.status || last.reason != step.reason) log.info("밖에서 연 PR: task={}, pr={}, {}, {}", task.id.value, number, step.status, step.reason)
        transactionTemplate.executeWithoutResult {
            // 보는 사이에 맡을 일을 바꿨다. 그때 거둔 질문을 다시 묻지 않게, 바꾸는 쪽(AutoMergeWriter, MergeWatcher)처럼 프로젝트를 먼저 잠근다.
            projectRepository.lock(projectId)
            if (autoMergeRepository.findPolicy(projectId).outside != policy.outside) return@executeWithoutResult endMerging(this, step)
            // 올린 쪽이 고쳐야 하는 PR이면 지금의 코드를 병합할지 묻지 않는다. 이미 받은 답은 CI를 다시 돌려 통과했을 때 쓴다.
            val kept: Inquiry? = question?.takeUnless { policy.outside != OutsideReview.MERGE || step.forgetsQuestion || step.question != null || (it.isOpen && step.status == AutoMergeStatus.RETURNED) }
            if (kept == null && last?.inquiryId != null) withdrawQuestion(task.id)
            val current: Inquiry? = step.question?.let { inquiryDesk.ask(it) } ?: kept
            mergeSender.save(this, step.status, step.reason, step.notice, current?.id)
            if (step.comment != null && step.notice != null) replyRepository.appendIfAbsent(Reply.once(keyOf(this, step.notice), repository, number, step.comment, Instant.now(clock)))
        }
    }

    // 시킨 병합을 GitHub가 하지 않았다. 병합하는 중으로 남으면 다른 PR이 기다리고, 나중에 사람이 병합한 것을 서버가 한 것으로 적는다.
    private fun endMerging(candidate: MergeCandidate, step: OutsideStep) {
        autoMergeRepository.find(candidate.task.id)?.takeIf { it.status == AutoMergeStatus.MERGING }?.let { autoMergeRepository.save(it.copy(status = AutoMergeStatus.WAITING, reason = step.reason, updatedAt = Instant.now(clock))) }
    }

    companion object {
        // 리뷰를 시작할 수 있는 상태. 취소한 뒤에도 새 commit이나 "/ade"는 본다.
        private val RESTING: Set<TaskStatus> = setOf(TaskStatus.PR_OPENED, TaskStatus.CANCELED, TaskStatus.FAILED)

        // 사람이나 PR을 올린 쪽을 기다리는 상태. 나머지는 ADE가 이어서 할 것이 있어 볼 때마다 움직인다.
        private val SETTLED: Set<AutoMergeStatus> = setOf(AutoMergeStatus.HELD, AutoMergeStatus.RETURNED)

        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
        private val REVIEW_AGAIN_DELAY: Duration = Duration.ofMinutes(5)
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)
        private const val MAX_NOTICE_LENGTH = 600
    }
}
