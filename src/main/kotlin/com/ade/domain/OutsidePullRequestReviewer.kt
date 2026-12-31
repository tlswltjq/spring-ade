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
// 코드를 고치거나 실행하지 않는다. 고치는 것은 PR을 올린 쪽이다. 병합까지 맡았으면(ReviewMode.MERGE) 판정한 뒤의 일은 OutsidePullRequestMerger가 한다. 진행은 자동 병합과 같은 곳(AutoMergeState)에 적는다.
@Component
@ConditionalOnWorker
class OutsidePullRequestReviewer(
    private val autoMergeJudge: AutoMergeJudge,
    private val outsidePullRequestMerger: OutsidePullRequestMerger,
    private val mergeSender: MergeSender,
    private val reviewedChanges: ReviewedChanges,
    private val inquiryDesk: InquiryDesk,
    private val projectRepository: ProjectRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val pullRequestRepository: PullRequestRepository,
    private val outsideChanges: OutsideChanges,
    private val outsideTalkReader: OutsideTalkReader,
    private val outsideApprovalJudge: OutsideApprovalJudge,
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
    fun isOn(task: Task): Boolean = task.projectId?.let { autoMergeRepository.findPolicy(it).mode != ReviewMode.OFF } == true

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
        if (policy.mode == ReviewMode.OFF || task.status !in RESTING) return
        val last: AutoMergeState? = autoMergeRepository.find(id)
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다.
        if (last?.status == AutoMergeStatus.MERGED) return
        val pullRequest: PullRequest = checkNotNull(pullRequestRepository.find(id))
        try {
            advance(task, projectId, policy, last, pullRequest, now)
        } catch (e: CommitUnreadableException) {
            // 다른 변경으로 보면 받은 답을 버린다. 앞에서 본 것을 그대로 두고 다음에 다시 받는다. 까닭은 화면에 보인다.
            log.warn("밖에서 연 PR의 커밋을 받지 못했다. 나중에 다시 한다: task={}, {}", id.value, e.cause.toString())
            if (last == null) mergeSender.save(MergeCandidate(task, projectId, pullRequest, now, policy, last), AutoMergeStatus.WAITING, AutoMergeState.UNREADABLE)
            else if (last.reason != AutoMergeState.UNREADABLE) autoMergeRepository.save(last.copy(status = AutoMergeStatus.WAITING, reason = AutoMergeState.UNREADABLE, updatedAt = Instant.now(clock)))
        }
    }

    private fun advance(task: Task, projectId: ProjectId, policy: AutoMergePolicy, last: AutoMergeState?, pullRequest: PullRequest, now: PullRequestSnapshot) {
        val earlierHeads: List<String>? = last?.let { findEarlierHeads(task, pullRequest.number, it, now.headCommit) }
        // 다른 변경을 두고 물은 것과 받은 답은 쓰지 않는다.
        val question: Inquiry? = last?.inquiryId?.takeIf { earlierHeads != null }?.let { inquiryDesk.read(it) }
        val candidate = MergeCandidate(task, projectId, pullRequest, now, policy, last, earlierHeads.orEmpty(), question)
        // 시킨 병합이 끝나는 중일 수 있다. 다른 것으로 바꾸지 않고 잠시 기다린다.
        if (mergeSender.isSent(candidate)) return
        (findUnready(candidate)?.let { keepRejection(candidate, it) } ?: judge(candidate))?.let { save(candidate, it) }
    }

    // 마지막으로 본 commit에 기준 branch를 합치기만 했거나 그것을 되돌렸으면, 그때까지의 commit들이 지금과 같은 변경이다. 하나라도 다르면 새 변경이고, null이다.
    private fun findEarlierHeads(task: Task, number: Int, last: AutoMergeState, head: String): List<String>? = when {
        last.headCommit == head -> last.earlierHeads
        head in last.earlierHeads || reviewedChanges.isOnlyBase(task, number, from = last.headCommit, to = head) -> last.earlierHeads + last.headCommit - head
        else -> null
    }

    // 아직 판정할 때가 아니면 그 까닭. 이미 읽은 것만으로 본다. GitHub의 PR에 그대로 보이는 것이라 댓글은 달지 않는다.
    private fun findUnready(candidate: MergeCandidate): OutsideStep? = with(candidate) {
        when {
            now.isDraft -> OutsideStep(AutoMergeStatus.RETURNED, "초안(draft) PR입니다. Ready for review로 변경하면 리뷰합니다.")
            now.baseBranch != task.baseBranch -> OutsideStep(AutoMergeStatus.RETURNED, "프로젝트의 기준 브랜치(`${task.baseBranch}`)를 대상으로 하는 PR만 리뷰합니다. 이 PR의 대상 브랜치는 `${now.baseBranch}`입니다.")
            pullRequest.conflicted -> OutsideStep(AutoMergeStatus.RETURNED, "기준 브랜치와 충돌합니다. PR 작성자가 충돌을 해결해 push하면 리뷰합니다.")
            else -> when (pullRequest.ciStatus) {
                CiStatus.PASSED -> null
                CiStatus.RUNNING -> waitForCi(this, "CI가 끝나기를 기다립니다.")
                CiStatus.FAILED -> OutsideStep(AutoMergeStatus.RETURNED, "CI가 실패했습니다. PR 작성자가 수정해 CI가 통과하면 리뷰합니다.")
                CiStatus.STOPPED -> OutsideStep(AutoMergeStatus.HELD, "CI가 취소됐거나 승인을 기다리고 있습니다. GitHub에서 CI를 다시 실행(Re-run)하거나 승인해 통과하면 리뷰합니다.")
                // CI가 없는 저장소의 PR도 코드는 볼 수 있다.
                null -> if (headSince?.isBefore(Instant.now(clock).minus(CI_START_LIMIT)) == true) null else waitForCi(this, "CI가 시작되기를 기다립니다. 30분이 지나도 시작하지 않으면 CI 결과 없이 리뷰합니다.")
            }
        }
    }

    // 기준 branch를 합치고 CI를 기다리는 사이에 다른 PR이 먼저 병합되지 않게 자리를 지킨다. 새 commit이면 다시 리뷰해야 하므로 내준다.
    private fun waitForCi(candidate: MergeCandidate, reason: String): OutsideStep = with(candidate) {
        val wasFirst: Boolean = mode == ReviewMode.MERGE && last?.status == AutoMergeStatus.ACTIVE && (last.headCommit == head || last.headCommit in earlierHeads)
        OutsideStep(if (wasFirst) AutoMergeStatus.ACTIVE else AutoMergeStatus.WAITING, reason)
    }

    // 아직 판정할 때가 아니어도, 그사이 Request changes로 리뷰한 것은 적어 둔다. 판정하기 전에 결정권자를 바꿔도 남는다. PR이 그대로면 다시 읽지 않는다.
    private fun keepRejection(candidate: MergeCandidate, step: OutsideStep): OutsideStep = with(candidate) {
        if (mode != ReviewMode.MERGE || last?.updatedAt?.minus(READ_OVERLAP)?.isAfter(now.updatedAt) == true) return step
        val scene: Scene = read(this)
        findRejection(scene)?.let { rejecting(this, step, it) } ?: step
    }

    private fun read(candidate: MergeCandidate) = Scene(candidate, OutsideReviews(candidate, taskFixReader.findAll(candidate.task.id)), outsideTalkReader.read(candidate))

    // 바꿀 것이 없으면 null이다.
    private fun judge(candidate: MergeCandidate): OutsideStep? {
        if (isUnchanged(candidate)) return null
        val scene: Scene = read(candidate)
        val reviews: OutsideReviews = scene.reviews
        val last: TaskFix? = reviews.last
        val answer: InquiryAnswer? = findAnswer(candidate)
        val decision: MergeDecision? = answer?.let { MergeDecision.of(it) }
        val isSettled: Boolean = decision == MergeDecision.MERGE && isSettledBy(scene, checkNotNull(candidate.question))
        val request: Remark? = findRequest(scene, scene.talk.answeredAt.takeIf { answer != null }, isDeclined = decision == MergeDecision.DECLINE)
        val isDecisive: Boolean = request != null && scene.talk.isDecisive(request)
        // 운영자가 다시 시켰으면 쓴 금액을 새로 센다. 다른 사람이나 PR을 올린 쪽의 말만으로는 상한을 늘리지 않는다. 올린 쪽은 AI일 수도 있다.
        if (request != null && requestPolicy.accepts(request.author)) restartBudget(candidate.task)
        // 병합한다고 답한 사람이 듣지 못한 거절이나 말. 정할 수 있는 사람이 그 뒤에 시킨 것이 있으면 먼저 리뷰하고, 통과하면 묻는다.
        val isUnheard: Boolean = decision == MergeDecision.MERGE && !isDecisive && (scene.talk.refusals.isNotEmpty() || scene.talk.findUnheard(reviews.readings).isNotEmpty())
        val rejection: Remark? = findRejection(scene)
        return when {
            rejection != null -> reject(candidate, rejection)
            // 리뷰하기 전에 병합하지 않기로 했다가 물렸다. 먼저 리뷰한다. 통과해도 묻는다.
            decision == MergeDecision.DECLINE && last == null && (scene.talk.isAnswerEdited || scene.talk.changed != null) -> start(scene)
            answer != null && scene.talk.isAnswerEdited -> ask(scene, describeEdited(scene, checkNotNull(candidate.question)), last)
            answer != null && (scene.talk.changed != null || isUnheard) -> ask(scene, describeChange(scene, checkNotNull(candidate.question)), last, isFinal = outsidePullRequestMerger.isFinal(checkNotNull(candidate.question)))
            // 글로 받은 답은 리뷰어가 읽어야 한다. 넘겨 하던 리뷰를 그만뒀거나, 그 답을 받기 전의 commit으로 되돌아왔거나, 리뷰하지 못해 다시 물었으면 다시 넘긴다. 그 뒤에 마음이 바뀌었으면 답을 기다린다.
            scene.talk.findWordsAfter(last).isNotEmpty() && scene.talk.changed == null && !scene.talk.isAnswerEdited -> {
                // 화면이나 PR에서 운영자가 답했으면 "/ade"로 시킨 것과 같다.
                if (answer != null && projectRepository.findMembers(candidate.projectId).any { it.equals(answer.by, ignoreCase = true) }) restartBudget(candidate.task)
                start(scene)
            }
            // 병합한다고 정한 뒤에 정할 수 없는 사람이 시킨 것은 새 의견이다. 아래의 proceed가 본다.
            request != null && (isDecisive || !isSettled) -> if (reviews.isExhausted && !isDecisive) holdUnread(scene, reviews.exhaustion) else start(scene, keepsQuestion = !isDecisive)
            decision == MergeDecision.DECLINE -> declined(answer.by, checkNotNull(candidate.question))
            isSettled -> proceed(scene, findHeardUntil(scene), candidate.question)
            last == null || reviews.isOutdated -> if (reviews.isExhausted) holdUnread(scene, reviews.exhaustion) else start(scene)
            // 알린 것이 아니어도 적는다. 그래야 PR이 그대로인 동안 댓글을 다시 읽지 않는다.
            last.result == null -> if (outsideApprovalJudge.findWaiting(scene.talk) != null) ask(scene, "리뷰를 취소해 현재 코드의 리뷰 결과가 없습니다.".takeUnless { reviews.hasResult }, review = null) else OutsideStep(AutoMergeStatus.HELD, "리뷰를 취소했습니다. 다시 요청하려면 PR에 `/ade`로 시작하는 댓글을 작성해 주세요.", last.reviewKey)
            // 에이전트가 답하지 않은 것뿐이라 물은 것과 받은 답을 지킨다.
            reviews.mayRepeat -> if (last.finishedAt?.isBefore(Instant.now(clock).minus(REVIEW_AGAIN_DELAY)) == true) start(scene, keepsQuestion = true, deepFor = (last.cause as FixCause.MergeReview).deepFor) else OutsideStep(AutoMergeStatus.WAITING, "리뷰를 완료하지 못했습니다. 잠시 뒤 다시 시도합니다.")
            last.result == FixResult.RETURNED -> returnToAuthor(scene, last)
            reviews.passed != null -> approve(scene, last, reviews.passed, candidate.question.takeIf { decision == MergeDecision.MERGE })
            candidate.mode == ReviewMode.REVIEW -> report(candidate, last)
            else -> ask(scene, "리뷰를 완료하지 못했습니다.".takeIf { last.isReviewUnfinished }, last)
        }
    }

    private fun declined(by: String?, question: Inquiry) = OutsideStep(AutoMergeStatus.RETURNED, "${by ?: "최종 결정권자"}가 병합하지 않기로 결정했습니다. 새 커밋을 push하면 다시 리뷰하고 병합 여부를 새로 확인합니다.", "declined ${question.id.value}")

    // 정할 수 있는 사람이 지금의 변경에 남긴 Request changes. 그 뒤에 누가 다시 정했거나 최종 결정권자가 Approve했으면 없다. 그때는 듣고 정한 것인지 보고, 아니면 묻는다.
    // 앞의 결정권자가 남긴 것이면 여기서 거절하지 않는다. 리뷰하고, 통과하면 지금의 결정권자에게 알리며 묻는다(findUndecided).
    private fun findRejection(scene: Scene): Remark? = with(scene) {
        if (candidate.mode != ReviewMode.MERGE) return null
        talk.refusals.map { it.remark }.lastOrNull { it.verdict == ReviewState.CHANGES_REQUESTED && talk.isDecisive(it) && candidate.isSameChange(it) }
            ?.takeIf { !talk.isSettledAfter(it.writtenAt) && talk.approval?.remark?.writtenAt?.isAfter(it.writtenAt) != true }
    }

    // 묻지 않고 PR을 올린 쪽이 고치기를 기다린다. 승인을 기다리고 있었으면 그 답으로 받고, 아니면 질문과 함께 적어 둔다.
    private fun reject(candidate: MergeCandidate, review: Remark): OutsideStep {
        val open: Inquiry? = findOpen(candidate, review)
        val step: OutsideStep = if (open != null) declined(review.author.login, open)
        else OutsideStep(AutoMergeStatus.RETURNED, "${review.author.login}가 변경을 요청했습니다(Request changes). 새 커밋을 push하면 다시 리뷰하고 병합 여부를 새로 확인합니다.", "rejected ${review.key}")
        return rejecting(candidate, step, review)
    }

    private fun rejecting(candidate: MergeCandidate, step: OutsideStep, review: Remark): OutsideStep =
        step.answering(ReviewAnswer(MergeDecision.DECLINE, review), if (findOpen(candidate, review) != null) null else outsidePullRequestMerger.createRejection(candidate, review))

    // 그 리뷰로 답할 수 있는, 답을 기다리는 질문.
    private fun findOpen(candidate: MergeCandidate, review: Remark): Inquiry? = candidate.question?.takeIf { it.isOpen && it.mayBeAnsweredBy(review.author.login) }

    // 리뷰어가 고칠 것을 적었다. 판정을 보고도 최종 결정권자가 Approve했으면 그 결정을 따른다. 그 Approve를 받을 수 없으면 까닭을 적어 묻는다.
    // 판정을 알리기 전에 한 Approve면 묻지 않고 판정에 함께 적는다. 고치는 것은 PR을 올린 쪽이다. 앞의 변경이나 오래전에 한 Approve로도 결정권자를 부르지 않는다. 고친 뒤에 물을 것이 있으면 그때 알린다.
    // Approve하면 병합한다고 적은 판정을 보고 했으면, 그 뒤에 설정을 바꿔 받을 수 없게 됐어도 묻는다. 두면 Approve한 사람은 병합되기만 기다린다.
    private fun returnToAuthor(scene: Scene, review: TaskFix): OutsideStep = with(scene) {
        val waiting: Remark? = outsideApprovalJudge.findWaiting(talk)?.takeIf { talk.isApprovalCurrent }
        val told: Reply? = findReply(candidate, review.reviewKey)
        if (waiting != null) ask(this, reason = null, review).takeIf { it.answer != null || (told != null && waiting.url !in told.body && (outsideApprovalJudge.findAge(candidate, waiting) == null || (VerdictWriter.OVERRIDE in told.body && told.sentAt?.isBefore(waiting.writtenAt) == true))) }?.let { return it }
        OutsideStep(AutoMergeStatus.RETURNED, "수정이 필요하다고 판정했습니다. PR 작성자가 수정한 커밋을 push하면 다시 리뷰합니다.", review.reviewKey, verdictWriter.returned(candidate, review, waiting))
    }

    // 병합한다는 답이 지금까지의 판정을 모두 알고 한 것이라 새로 볼 판정이 없는지. 리뷰가 고칠 것을 적었거나 사람에게 넘겼거나 등급을 빠뜨렸으면 그것을 듣고 답한 것이어야 한다. 마지막 리뷰만 보면 그 앞의 것을 놓친다.
    // 나머지는 답한 뒤에 시작한 리뷰면 그 판정을 본다.
    private fun isSettledBy(scene: Scene, question: Inquiry): Boolean = with(scene.reviews) {
        findUndecidedHolds(scene).isEmpty() && unsolved.all { it.reviewKey in question.told } &&
            (last == null || last.reviewKey in question.told || !last.createdAt.isAfter(checkNotNull(question.answer).answeredAt))
    }

    // 알리거나 물은 뒤와 차례를 기다릴 때는 무언가 바뀌었을 때만 다시 읽는다. PR의 updated_at이 바뀌지 않는 것도 있어 가끔은 그냥 본다.
    private fun isUnchanged(candidate: MergeCandidate): Boolean = with(candidate) {
        if (last == null || last.headCommit != head || last.policyVersion != policy.version || now.updatedAt.isAfter(last.updatedAt) || !last.updatedAt.isAfter(Instant.now(clock).minus(LOOK_ANYWAY))) return false
        if (question?.answer?.answeredAt?.isAfter(last.updatedAt) == true) return false
        (last.notified != null && last.status in SETTLED) || (last.status == AutoMergeStatus.WAITING && last.reason == AutoMergeState.MERGE_NEXT && autoMergeRepository.hasOtherActive(projectId, task.id))
    }

    // 지금의 변경을 두고 받은 답. 판정만 하기로 바꿨거나, 답한 뒤에 PR을 닫았다가 다시 열었으면 따르지 않는다.
    private fun findAnswer(candidate: MergeCandidate): InquiryAnswer? =
        candidate.question?.answer?.takeIf { candidate.mode == ReviewMode.MERGE && candidate.last?.closedAt?.isAfter(it.answeredAt) != true }

    // 처음 보는 변경이면 바로 리뷰한다. 리뷰했거나, 리뷰하지 못한다고 알렸거나, 답을 받은 뒤에 시킨 것만 찾는다.
    // 병합하지 않는다고 답한 변경은 운영자나 최종 결정권자가 시켰을 때만 다시 본다.
    private fun findRequest(scene: Scene, answeredAt: Instant?, isDeclined: Boolean): Remark? = with(scene) {
        val seenAt: Instant = reviews.lastSeenAt ?: candidate.headSince?.takeIf { candidate.last?.notified != null } ?: answeredAt ?: return@with null
        // 백업에서 되살리기 전에 시킨 것은 이미 했는지 알 수 없어 듣지 않는다. 지금의 질문보다 앞서 시킨 것은 그것까지 보고 물은 것이다.
        val since: Instant = listOfNotNull(seenAt, answeredAt, restorationRepository.findLast(), candidate.question?.askedAt?.minus(READ_OVERLAP)).max()
        talk.findRequest(since)?.takeIf { !isDeclined || talk.isDecisive(it) }
    }

    // 병합한다고 답할 때까지 답한 사람이나 리뷰어가 읽은 의견의 끝. 끝내지 못한 리뷰도 친다. 끝내지 못한 것을 알고 답한 것이라, 같은 의견으로 또 리뷰하지 않는다. 사람이 리뷰를 취소했으면 읽지 않은 것이 있어도 답이 끝이다.
    private fun findHeardUntil(scene: Scene): Instant = with(scene) {
        val isCanceled: Boolean = reviews.last != null && reviews.last.result == null
        checkNotNull(if (isCanceled) talk.answeredAt else talk.findHeardUntil(reviews.last?.createdAt))
    }

    // 병합하기로 정한 뒤에 달린 의견이 있으면 그것을 보고 다시 리뷰한다. 없으면 병합한다. decision은 병합한다고 답한 질문이다.
    private fun proceed(scene: Scene, approvedAt: Instant, decision: Inquiry?): OutsideStep? = with(scene) {
        // 다시 리뷰할 수 없어 물은 것이면 답이 끝이다. 댓글마다 저절로 답하는 쪽 때문에 결정권자를 끝없이 부르지 않는다.
        val isFinal: Boolean = decision != null && outsidePullRequestMerger.isFinal(decision)
        // 병합한다고 답한 뒤에 정할 수 있는 사람이 쓴 말은 앞에서 다시 물었다(OutsideTalk.findUnheard). PR을 올린 bot은 말할 때마다 새로 보지 않는다. "/ade"로 시킨 것은 본다.
        val opinions: List<Remark> = talk.findOpinions(approvedAt).filterNot { if (talk.isDecisive(it) || talk.isAskedAgain(it)) decision != null else isFinal || (!it.isRequest && candidate.now.isByBot && it.author.login == candidate.now.author) }
        when {
            // 앞에서 확인한 뒤에 기준 branch를 되돌렸으면, 합쳐진 것이 더는 기준 branch의 코드가 아니다. 지금의 commit을 새 변경으로 본다.
            candidate.earlierHeads.isNotEmpty() && !isStillSame(candidate, reviews.last) -> start(Scene(candidate.asNewChange(), reviews, talk)).startingOver()
            // 병합한다는 답은 남긴다. 리뷰가 통과하면 다시 묻지 않는다.
            opinions.isNotEmpty() && !reviews.isExhausted -> start(scene, keepsQuestion = decision != null)
            opinions.isNotEmpty() -> ask(scene, "새로운 의견이 추가로 등록됐습니다. ${reviews.exhaustion}", reviews.last, isFinal = true)
            else -> decision?.let { outsidePullRequestMerger.findNews(candidate, it) }?.let { ask(scene, it, reviews.last, isFinal) } ?: outsidePullRequestMerger.merge(candidate, reviews.last, decision)
        }
    }

    private fun isStillSame(candidate: MergeCandidate, review: TaskFix?): Boolean = with(candidate) {
        val from: String = review?.headCommit ?: change
        // 합친 것을 되돌렸으면 거꾸로다.
        from == head || reviewedChanges.isOnlyBase(task, number, from, to = head) || reviewedChanges.isOnlyBase(task, number, from = head, to = from)
    }

    private fun restartBudget(task: Task) = transactionTemplate.executeWithoutResult { taskRepository.restartBudget(task.id) }

    // keepsQuestion이면 물은 것을 거두지 않는다. PR을 올린 쪽이 거듭 시킬 때마다 결정권자를 새로 부르지 않게 하고, 받은 답도 지킨다. deepFor가 있으면 깊은 리뷰다.
    private fun start(scene: Scene, keepsQuestion: Boolean = false, deepFor: String? = null): OutsideStep = with(scene.candidate) {
        val files: List<ChangedFile> = outsideChanges.read(this)
        if (files.isEmpty()) return OutsideStep(AutoMergeStatus.RETURNED, "변경된 파일이 없습니다.", "$change empty")
        if (AutoMergeRules.isTooLong(files)) return holdUnread(scene, "${AutoMergeRules.TOO_LONG} PR을 나눠서 올리면 리뷰합니다.")
        // 에이전트가 없거나 쓸 금액이 남지 않았다.
        autoMergeJudge.findReviewerProblem(this, scene.reviews.fixes)?.let { return holdUnread(scene, "${it.reason} ADE 운영자가 PR에 `/ade`로 시작하는 댓글을 작성하면 다시 진행합니다.") }
        val reviewer: String = checkNotNull(policy.reviewer)
        if (!fixStarter.start(task, head, FixCause.MergeReview(reviewer, task.baseBranch, deepFor))) return OutsideStep(AutoMergeStatus.WAITING, "곧 리뷰를 시작합니다.")
        OutsideStep(AutoMergeStatus.WAITING, if (deepFor == null) "$reviewer 에이전트가 리뷰합니다." else "$reviewer 에이전트가 심층 리뷰를 진행합니다. $deepFor", forgetsQuestion = !keepsQuestion)
    }

    // 리뷰를 시작하지 못했다.
    private fun holdUnread(scene: Scene, reason: String): OutsideStep = with(scene.candidate) {
        val answer: InquiryAnswer? = question?.answer
        when {
            mode == ReviewMode.REVIEW -> OutsideStep(AutoMergeStatus.HELD, reason, "$change $reason".cutTo(MAX_NOTICE_LENGTH), verdictWriter.unread(reason))
            answer == null -> ask(scene, reason, review = null, isFinal = true)
            MergeDecision.of(answer) == MergeDecision.MERGE -> ask(scene, "${question.answerName} 이후 새로운 의견이 등록되어 다시 리뷰하려 했지만 진행하지 못했습니다. $reason", review = null, isFinal = true)
            MergeDecision.of(answer) == MergeDecision.DECLINE -> ask(scene, "다시 리뷰하려 했지만 진행하지 못했습니다. $reason", review = null, isFinal = true)
            // 글로 답해 다시 리뷰하려던 것이다. 또 글로 답하면 같은 데서 막힌다.
            else -> ask(scene, "${question.id.label}의 답변을 받았지만 다시 리뷰하지 못했습니다. 현재는 의견을 직접 작성해도 진행할 수 없으므로 1번이나 2번을 선택해 주세요. $reason", review = null, isFinal = true)
        }
    }

    // 결정권자에게 묻는다. 리뷰어가 넘긴 것을 아직 정하지 않았거나 고칠 것을 적었으면, 다른 까닭으로 묻더라도 그 리뷰를 함께 알린다. 넘긴 것은 그 뒤의 리뷰가 통과해도 답할 사람이 까닭을 알아야 한다.
    // 규칙에 걸렸거나 리뷰어가 넘긴 것뿐이면 reason이 없다. review는 풀리지 않은 것이 없을 때 보일 리뷰다.
    private fun ask(scene: Scene, reason: String?, review: TaskFix?, isFinal: Boolean = false): OutsideStep = with(scene) {
        val held: List<TaskFix> = (findUndecidedHolds(this) + listOfNotNull(review?.takeIf { it.isReviewHeld && reason == null })).distinctBy { it.number }
        // 등급 때문에 넘긴 것이 여럿이면 가장 높은 것만 보인다.
        val shown: List<TaskFix> = (held.filter { it.result == FixResult.HELD } + listOfNotNull(findHighest(held)) + reviews.unsolved).distinctBy { it.number }.sortedBy { it.number }
        val isNew: Boolean = candidate.question?.let { question ->
            reviews.unsolved.any { it.reviewKey !in question.told } || held.any { review -> (reviews.findSameGrade(review) + review).none { it.reviewKey in question.told } }
        } == true
        // 답하는 사람이 결정권자가 아닐 수도 있어, 결정권자가 한 말 가운데 쓰지 못한 것을 알린다. 다 적지 못한 것이 있으면 이 답을 받은 뒤에 또 묻는다.
        val refusals: List<SentAnswer> = talk.refusals.take(MAX_REFUSALS)
        val unheard: List<SentAnswer> = findUntold(this)
        val told: String? = listOfNotNull(reason, describeDeclined(talk), describeWords(talk.findWordsAfter(reviews.lastRead)), describe(refusals), describeUnheard(unheard)).distinct().filter { it == reason || it !in reason.orEmpty() }.joinToString(" ").ifEmpty { null }
        val asking = OutsideAsking(told, held, describe(this, held), shown.ifEmpty { listOfNotNull(review) }, refusals + unheard, isNew, isFinal, reviews.unfinished)
        val waiting: Remark? = outsideApprovalJudge.findWaiting(talk)
        if (waiting == null || !outsideApprovalJudge.isInformed(candidate, reviews, talk, asking, waiting)) return outsidePullRequestMerger.ask(candidate, asking, unused = waiting, note = describeUnused(this, waiting))
        val step: OutsideStep = outsidePullRequestMerger.ask(candidate, asking)
        OutsideStep(AutoMergeStatus.WAITING, AutoMergeState.MERGE_SOON, step.notice, question = step.question, answer = ReviewAnswer(MergeDecision.MERGE, waiting))
    }

    // Approve했는데 왜 다시 묻는지 알린다. waiting은 아직 답으로 받지 않은 Approve다. 앞의 변경에 한 것은 그때 답으로 받았어도 알린다.
    private fun describeUnused(scene: Scene, waiting: Remark?): String? = with(scene) {
        val approval: Remark = talk.approval?.remark ?: return null
        when {
            !talk.isApprovalCurrent -> "${approval.author.login}의 Approve는 이전 커밋${approval.review?.commit?.let { commit -> "(${commit.take(COMMIT_LENGTH)})" }.orEmpty()}에 남긴 것이라 현재 코드의 승인으로 처리하지 않았습니다."
            waiting != null -> "${approval.author.login}의 Approve는 ${outsideApprovalJudge.findAge(candidate, waiting) ?: "이 내용을 알리기"} 전에 남긴 것이라 승인으로 처리하지 않았습니다. 내용을 확인한 뒤 다시 결정해 주세요."
            else -> null
        }
    }

    // 리뷰어가 사람에게 넘겼거나 높은 등급을 매겼는데 아직 정하지 않은 것. 그 리뷰를 듣고 정한 것만 친다. 다른 것을 물은 질문의 답이나, 리뷰하는 동안 다른 뜻으로 시킨 것은 치지 않는다.
    private fun findUndecidedHolds(scene: Scene): List<TaskFix> = with(scene) {
        reviews.held.filterNot { held ->
            talk.findQuestionsOn(held).any { isDecided(this, it) } ||
                // 같은 등급을 이미 알렸으면, 병합한다고 답한 뜻이 그대로거나 이 리뷰가 끝난 뒤에 정한 것도 친다. 그전에 다른 말로 답했으면 리뷰어가 그것을 보고도 높은 등급을 매긴 것이다.
                reviews.findSameGrade(held).flatMap { talk.findQuestionsOn(it) }.any { talk.isApproval(it) || isDecided(this, it, since = checkNotNull(held.finishedAt)) } ||
                // 고칠 것을 적은 댓글은 올린 쪽에 한 말이다. 거기에 적힌 높은 등급을 사람이 정한 것으로 치지 않는다.
                held.isReviewHeld && findReply(candidate, held.reviewKey)?.sentAt?.let { sentAt -> talk.findDecisiveRequests(sentAt).any { requestPolicy.accepts(it.author) } } == true
        }
    }

    // 물은 것에 답했거나, PR에 단 뒤 거두기 전에 운영자가 답 대신 "/ade"로 시켰는지. 결정권자가 그렇게 쓴 것은 번호 없이 답한 것이라 여기서 보지 않는다(OutsideTalk.refusals). 거둔 뒤의 말은 그사이에 나온 다른 판정을 두고 한 것일 수 있다.
    private fun isDecided(scene: Scene, question: Inquiry, since: Instant = Instant.MIN): Boolean =
        question.answer?.answeredAt?.isAfter(since) == true ||
            replyRepository.findSentAt(question)?.let { scene.talk.findDecisiveRequests(maxOf(it, since)) }.orEmpty().any { question.isOpenAt(it.writtenAt) && requestPolicy.accepts(it.author) }

    // 넘긴 리뷰를 사람에게 알리는 말.
    private fun describe(scene: Scene, held: List<TaskFix>): String? = with(scene) {
        val handed: TaskFix? = held.lastOrNull { it.result == FixResult.HELD }
        val graded: TaskFix? = findHighest(held)
        listOfNotNull(
            handed?.let { if (it.number == reviews.last?.number) "리뷰에서 담당자의 결정이 필요한 사항이 발견됐습니다." else "이전 리뷰에서 담당자의 결정이 필요하다고 한 사항이 아직 결정되지 않았습니다." },
            graded?.let { "${if (it.number == reviews.last?.number) "" else "이전 리뷰 결과입니다. "}${autoMergeJudge.findGradeProblem(it)}" },
            reviews.findings?.let { "마지막으로 완료한 리뷰에서 수정이 필요한 사항이 발견됐습니다." },
        ).joinToString(" ").ifEmpty { null }
    }

    // 등급 때문에 넘긴 것 가운데 가장 높은 것. 같으면 나중의 것이다.
    private fun findHighest(held: List<TaskFix>): TaskFix? = held.filter { it.result != FixResult.HELD }.maxWithOrNull(compareBy({ it.grade }, { it.number }))

    // 판정만 하기로 한 PR을 리뷰어가 통과시키지 않았다.
    private fun report(candidate: MergeCandidate, review: TaskFix): OutsideStep =
        if (review.isReviewUnfinished) OutsideStep(AutoMergeStatus.HELD, "리뷰를 완료하지 못했습니다.", review.reviewKey, verdictWriter.unfinished(review))
        else OutsideStep(AutoMergeStatus.HELD, "담당자의 확인이 필요하다고 판정했습니다.", review.reviewKey, verdictWriter.held(candidate, review))

    // 리뷰어가 통과시켰다. 사람이 정할 것이 남았으면 묻고, 크기 같은 규칙에만 걸렸으면 깊은 리뷰를 한 번 더 한다. 걸린 것이 없으면 판정을 알린 다음에 병합한다. 알린 뒤에 다른 사람이 멈추게 할 틈이 있다.
    // passed는 통과시킨 리뷰고, last는 이 변경의 마지막 리뷰다. 깊은 리뷰를 끝내지 못했을 때만 다르다. decision은 이 리뷰 전에 병합한다고 답한 질문이다. 등급과 규칙 때문에 물은 것은 이미 정했다.
    private fun approve(scene: Scene, last: TaskFix, passed: TaskFix, decision: Inquiry?): OutsideStep? = with(scene) {
        val undecided: String? = findUndecided(this)
        val held: List<TaskFix> = findUndecidedHolds(this)
        if (decision != null) return if (undecided == null && held.isEmpty()) proceed(this, maxOf(passed.createdAt, findHeardUntil(this)), decision) else ask(this, undecided, passed)
        val files: List<ChangedFile> = outsideChanges.read(candidate)
        val problems: List<RuleProblem> = outsideChanges.findRuleProblems(candidate, files)
        // 파일은 범위 안이어도 등급이 벗어났다. 판정만 하면 승인 없이 병합하는 PR이 없어 보지 않는다.
        val outOfScope: String? = if (candidate.mode == ReviewMode.MERGE) AutoMergeRules(candidate.policy).findOutOfScope(passed.grade) else null
        // 깊은 리뷰로 풀리지 않는 것이 있으면 깊은 리뷰를 하지 않는다. 그 결과가 어떻든 사람에게 간다.
        val isForPerson: Boolean = undecided != null || held.isNotEmpty() || passed.isReviewHeld || candidate.pullRequest.ciStatus == null || outOfScope != null || problems.any { !it.byDeepReview }
        val doubt: String? = if (isForPerson || passed.isDeepReview) null else autoMergeJudge.findDoubt(candidate, reviews.fixes, files)
        val unreadable: String? = if (doubt == null || last.isReviewUnfinished) null else autoMergeJudge.findReviewerProblem(candidate, reviews.fixes)?.reason
        // 물은 뒤에 저절로 풀려 보여도 부른 사람의 답을 기다린다. 규칙을 바꿨으면 다시 본다.
        val isWaiting: Boolean = candidate.question?.isOpen == true && candidate.last?.policyVersion == candidate.policy.version
        if (doubt != null && !last.isReviewUnfinished && unreadable == null && !isWaiting) return start(this, deepFor = doubt)
        val reason: String? = listOfNotNull(
            undecided, "실행된 CI가 없습니다.".takeIf { candidate.pullRequest.ciStatus == null },
            if (last.isReviewUnfinished) "심층 리뷰를 완료하지 못했습니다." else unreadable?.let { "심층 리뷰를 진행하지 못했습니다. $it" }, doubt,
            outOfScope.takeIf { problems.none { it.keys == AutoMergeRules.SCOPE } },
        ).joinToString(" ").ifEmpty { null }
        // 깊은 리뷰가 등급을 빠뜨린 것이면 거기에 적은 것도 사람이 보아야 한다.
        val shown: TaskFix = reviews.unsolved.lastOrNull() ?: passed
        if (candidate.mode == ReviewMode.REVIEW) {
            val told: List<String> = listOfNotNull(reason, describe(this, (held + listOfNotNull(passed.takeIf { it.isReviewHeld })).distinctBy { it.number }))
            return OutsideStep(
                AutoMergeStatus.HELD, "병합 가능하다고 판정했습니다. 병합은 직접 진행해야 합니다.", last.reviewKey,
                verdictWriter.approved(candidate, shown, told.joinToString(" ").ifEmpty { null }, problems.filterNot { passed.isDeepReview && it.byDeepReview }),
            )
        }
        if (isForPerson || reason != null || isWaiting) return ask(this, reason ?: "이전에 담당자 확인을 요청한 PR입니다.".takeUnless { isForPerson }, shown, isFinal = unreadable != null)
        val notice = "${passed.reviewKey} merge"
        val announced: Reply? = findReply(candidate, notice)
        when {
            announced?.sentAt != null -> proceed(this, passed.createdAt, decision = null)
            announced?.isGivenUp(Instant.now(clock)) == true -> OutsideStep(AutoMergeStatus.HELD, "병합 가능하다고 판정했지만 PR에 댓글을 등록하지 못해 병합하지 않았습니다. 다시 요청하려면 PR에 `/ade`로 시작하는 댓글을 작성해 주세요.", notice)
            else -> OutsideStep(AutoMergeStatus.WAITING, AutoMergeState.MERGE_SOON, notice, verdictWriter.approvedToMerge(candidate, passed, files), forgetsQuestion = true)
        }
    }

    // 리뷰어가 통과시켰어도 사람이 정해야 하는 까닭 가운데, 리뷰어가 넘긴 것(findUndecidedHolds)이 아닌 것. PR을 올린 쪽의 말을 보고 통과시켰을 수 있어, 사람이 한 말로만 풀린다.
    private fun findUndecided(scene: Scene): String? = with(scene) {
        when {
            talk.refusals.isNotEmpty() -> describe(talk.refusals.take(MAX_REFUSALS))
            // 앞의 질문을 거뒀어도, 병합한다고 정한 뒤에 멈추라고 한 말은 남는다.
            talk.findUnheard(reviews.readings).isNotEmpty() -> describeUnheard(findUntold(this))
            // 마음이 바뀌었다고 물은 것을 CI가 다시 돌아 거뒀다.
            talk.changed != null && talk.findWordsAfter(reviews.last).isNotEmpty() -> describeWords(talk.findWordsAfter(reviews.last))
            talk.isAnswerEdited -> if (talk.isAnsweredByReview) "이전에 답변으로 받은 리뷰가 취소되거나 삭제됐습니다." else "이전에 답변으로 받은 댓글이 수정되거나 삭제됐습니다."
            talk.declined != null -> describeDeclined(talk)
            candidate.last?.closedAt?.let { talk.isDecidedAfter(it) } == false -> "닫았다가 다시 연 PR입니다."
            else -> null
        }
    }

    // 물을 때 옮겨 적을, 정할 수 있는 사람의 말. 다 적지 못한 것은 이 답을 받은 뒤에 또 묻는다.
    private fun findUntold(scene: Scene): List<SentAnswer> = with(scene) { (talk.findUntold(reviews.readings) - talk.refusals.toSet()).take(MAX_REFUSALS) }

    // question에 답한 댓글이나 리뷰를 더는 그 답으로 읽을 수 없다. 리뷰는 답한 사람이 저장소의 권한을 잃어도 그렇다.
    private fun describeEdited(scene: Scene, question: Inquiry): String = when {
        scene.talk.isReviewDismissed -> "${question.answer?.by}의 리뷰가 취소(Dismiss)되어 다시 확인을 요청합니다."
        scene.talk.isAnsweredByReview -> "${question.answer?.by}의 리뷰를 더 이상 답변으로 사용할 수 없어 다시 확인을 요청합니다. 리뷰가 삭제됐거나 저장소 권한이 변경됐습니다."
        else -> "${question.id.label}에 답변한 댓글이 수정되거나 삭제되어 다시 확인을 요청합니다."
    }

    // question에 받은 답과 다른 말이 있다.
    private fun describeChange(scene: Scene, question: Inquiry): String {
        val other: SentAnswer = scene.talk.changed ?: scene.talk.refusals.lastOrNull() ?: return "${question.answerName} 이후 병합 승인자가 확인하지 못한 의견이 있어 다시 확인을 요청합니다."
        describeReview(other)?.let { return "${question.answerName}${if (question.answer?.answeredAt?.isBefore(other.remark.writtenAt) == true) " 이후" else "과"} 다른 리뷰가 있어 다시 확인을 요청합니다. $it" }
        return "${other.remark.author.login}가 ${if (scene.talk.isAnsweredByReview) "${question.answerName}와" else "${question.id.label}에 기존 답변과"} 다른 답변을 작성했습니다. 답변은 하나만 반영하므로 다시 확인을 요청합니다."
    }

    private fun describeDeclined(talk: OutsideTalk): String? = talk.declined?.let { "이전에 ${it.by ?: "최종 결정권자"}가 병합하지 않기로 결정한 PR입니다.${if (it.isReview) " 리뷰: ${it.url}" else ""}" }

    private fun describe(refusals: List<SentAnswer>): String? =
        refusals.ifEmpty { null }?.joinToString(" ") { describeReview(it) ?: "${it.remark.author.login}가 이전에 작성한 답변(${shorten(InquiryRemark.textOf(it.remark))})은 반영되지 않았습니다.${linkToFull(it.remark)}" }

    // 댓글이면 null이다.
    private fun describeReview(sent: SentAnswer): String? = with(sent.remark) {
        when (verdict) {
            ReviewState.APPROVED -> "${author.login}가 Approve로 리뷰했습니다."
            ReviewState.CHANGES_REQUESTED -> "${author.login}가 변경을 요청했습니다(Request changes).${if (sent.isWritten) " 요청 내용: ${shorten(InquiryRemark.textOf(this))}" else ""} 리뷰: $url"
            ReviewState.DISMISSED -> "${author.login}의 리뷰가 취소(Dismiss)됐습니다."
            ReviewState.COMMENTED, null -> null
        }
    }

    private fun describeWords(words: List<Inquiry>): String? =
        words.takeLast(MAX_REFUSALS).ifEmpty { null }?.joinToString(" ") { "${it.id.label}에 직접 작성한 답변(${shorten(checkNotNull(it.answer).text)})은 아직 리뷰에 반영되지 않았습니다." }

    private fun describeUnheard(words: List<SentAnswer>): String? =
        words.ifEmpty { null }?.joinToString(" ") { "${it.remark.author.login}가 작성한 의견(${shorten(InquiryRemark.textOf(it.remark))})이 있습니다.${linkToFull(it.remark)}" }

    // 길면 가운데를 뺀다. "그래서 병합하지 마세요"처럼 하려던 말은 끝에 적기 쉽다. 주소의 가운데에서 자르면 다른 곳을 가리켜, 걸친 주소는 통째로 뺀다.
    private fun shorten(text: String): String {
        val line: String = inOneLine(text)
        if (!isLong(line)) return line
        val addresses: List<IntRange> = ADDRESS.findAll(line).map { it.range }.toList()
        val head: Int = MAX_QUOTE_LENGTH.let { end -> addresses.find { end in it }?.first ?: end }
        val tail: Int = (line.length - MAX_QUOTE_LENGTH).let { start -> addresses.find { start in it }?.let { it.last + 1 } ?: start }
        return "${line.take(head).dropLastWhile { it.isHighSurrogate() }.trimEnd()} … ${line.drop(tail).dropWhile { it.isLowSurrogate() }.trimStart()}".trim()
    }

    // 가운데를 뺐으면 전체를 볼 곳.
    private fun linkToFull(remark: Remark): String = if (isLong(inOneLine(InquiryRemark.textOf(remark)))) " 전체: ${remark.url}" else ""

    private fun isLong(line: String): Boolean = line.length > MAX_QUOTE_LENGTH * 2

    // 접는 표시는 닫히지 않으면 그 뒤의 선택지까지 접혀 뺀다.
    private fun inOneLine(text: String): String = AnswerText.oneLine(FOLD.replace(InquiryRemark.withoutSignature(text), " "))

    // 그것을 알린 댓글. CI를 다시 돌리면 알린 것(AutoMergeState.notified)이 지워졌다가 같은 것으로 돌아온다. 그때 또 달지 않게 댓글로 찾는다.
    private fun findReply(candidate: MergeCandidate, notice: String): Reply? = replyRepository.find(VerdictWriter.replyIdOf(candidate.task, notice))

    private fun save(candidate: MergeCandidate, step: OutsideStep) = with(candidate) {
        if (last?.status != step.status || last.reason != step.reason) log.info("밖에서 연 PR: task={}, pr={}, {}, {}", task.id.value, number, step.status, step.reason)
        transactionTemplate.executeWithoutResult {
            // 보는 사이에 맡을 일을 바꿨다. 그때 거둔 질문을 다시 묻지 않게, 바꾸는 쪽(AutoMergeWriter, MergeWatcher)처럼 프로젝트를 먼저 잠근다.
            projectRepository.lock(projectId)
            if (autoMergeRepository.findPolicy(projectId).modeOf(task) != mode) return@executeWithoutResult endMerging(this, step)
            // 보는 사이에 답을 받았다. 지금 적으면 그 답을 잃거나, 답보다 나중에 본 것이 되어 한동안 다시 읽지 않는다(isUnchanged). 적지 않고 다음에 그 답과 함께 본다.
            // 새 변경으로 보고 다시 시작할 때(startsOver)는 적는다. 앞의 변경에 한 응답이라 쓰지 않는다. 적지 않으면 그 승인으로 새 변경을 병합한다.
            if (question?.isOpen == true && (step.status in SETTLED || step.answer != null || (step.forgetsQuestion && !step.startsOver)) && !inquiryDesk.isStillOpen(question)) return@executeWithoutResult endMerging(this, step)
            // 리뷰로 받은 답은 기다리던 질문에 적는다. 묻기 전에 한 리뷰면 물을 것과 함께 적는다.
            val answered: Inquiry? = step.answer?.let { if (step.question != null) inquiryDesk.record(step.question, it, isTold = it.decision == MergeDecision.MERGE) else question?.let { open -> inquiryDesk.answer(open.id, it.choice, it.by, it.url) } }
            // 올린 쪽이 고쳐야 하는 PR이면 지금의 코드를 병합할지 묻지 않는다. 이미 받은 답은 CI를 다시 돌려 통과했을 때 쓴다.
            val kept: Inquiry? = answered ?: question?.takeUnless { mode != ReviewMode.MERGE || step.forgetsQuestion || step.question != null || (it.isOpen && step.status == AutoMergeStatus.RETURNED) }
            if ((kept == null || step.question != null) && last?.inquiryId != null) withdrawQuestion(task.id)
            val current: Inquiry? = step.question?.takeIf { answered == null }?.let { inquiryDesk.ask(it) } ?: kept
            mergeSender.save(if (step.startsOver) asNewChange() else this, step.status, step.reason, step.notice, current?.id)
            if (step.comment != null && step.notice != null && !isToldInWords(this, step)) replyRepository.appendIfAbsent(Reply.once(VerdictWriter.replyKeyOf(task, step.notice), repository, number, step.comment, Instant.now(clock)))
        }
    }

    // 이유를 글로 적은 알림(notice)을 이미 했다. 댓글의 id도 그 글로 만들어, 서버를 업데이트하며 문구가 바뀌면 전에 단 댓글을 찾지 못한다.
    // 리뷰의 번호로 적은 알림은 댓글 없이도 적힌다. 취소한 리뷰를 다시 시도하면 번호가 같아, 여기에서 막으면 판정 댓글이 빠진다.
    private fun isToldInWords(candidate: MergeCandidate, step: OutsideStep): Boolean = step.notice != null && step.reason in step.notice && step.notice == candidate.last?.notified

    // 시킨 병합을 GitHub가 하지 않았다. 병합하는 중으로 남으면 다른 PR이 기다리고, 나중에 사람이 병합한 것을 서버가 한 것으로 적는다.
    private fun endMerging(candidate: MergeCandidate, step: OutsideStep) {
        autoMergeRepository.find(candidate.task.id)?.takeIf { it.status == AutoMergeStatus.MERGING }?.let { autoMergeRepository.save(it.copy(status = AutoMergeStatus.WAITING, reason = step.reason, updatedAt = Instant.now(clock))) }
    }

    // 지금의 변경과, 그것을 리뷰하고 두고 한 말.
    private class Scene(val candidate: MergeCandidate, val reviews: OutsideReviews, val talk: OutsideTalk)

    companion object {
        // 리뷰를 시작할 수 있는 상태. 취소한 뒤에도 새 commit이나 "/ade"는 본다.
        private val RESTING: Set<TaskStatus> = setOf(TaskStatus.PR_OPENED, TaskStatus.CANCELED, TaskStatus.FAILED)

        // 사람이나 PR을 올린 쪽을 기다리는 상태. 나머지는 ADE가 이어서 할 것이 있어 볼 때마다 움직인다.
        private val SETTLED: Set<AutoMergeStatus> = setOf(AutoMergeStatus.HELD, AutoMergeStatus.RETURNED)

        private val LOOK_ANYWAY: Duration = Duration.ofMinutes(10)
        private val REVIEW_AGAIN_DELAY: Duration = Duration.ofMinutes(5)
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(30)

        // GitHub의 시각은 초 단위이고 이 컴퓨터와 어긋날 수 있어 겹쳐 읽는다.
        private val READ_OVERLAP: Duration = Duration.ofMinutes(1)
        private const val MAX_NOTICE_LENGTH = 600
        private const val COMMIT_LENGTH = 7
        // 길면 앞과 뒤를 이만큼씩 옮긴다.
        private const val MAX_QUOTE_LENGTH = 100
        private val ADDRESS = Regex("https?://\\S+")
        private val FOLD = Regex("(?i)</?(?:details|summary)[^<>]*>")
        private const val MAX_REFUSALS = 5
    }
}
