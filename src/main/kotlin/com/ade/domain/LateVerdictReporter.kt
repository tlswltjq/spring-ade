package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.RestorationRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 리뷰한 결과를 알리기 전에 사람이 병합한 PR에 그 결과를 한 번 남긴다.
// 판정은 리뷰가 끝난 뒤 PR을 다시 볼 때 알린다(OutsidePullRequestReviewer, AutoMerger). 그사이 병합되면 PR을 더 보지 않아, 리뷰한 것이 GitHub에 남지 않는다.
// 리뷰하는 도중에 병합된 PR은 리뷰가 끝난 뒤에 남긴다. 병합을 막거나 되돌리지 않는다. 병합하지 않고 닫은 PR과 끝내지 못한 리뷰는 남기지 않는다.
@Component
@ConditionalOnWorker
class LateVerdictReporter(
    private val pullRequestRepository: PullRequestRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val replyRepository: ReplyRepository,
    private val inquiryRepository: InquiryRepository,
    private val restorationRepository: RestorationRepository,
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val verdictWriter: VerdictWriter,
    private val pullRequestWriter: PullRequestWriter,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 1분마다 부른다(TrackPullRequests). 병합된 것을 알아챈 때와 리뷰가 끝난 때 가운데 나중에 남긴다. 서버가 꺼져 있었어도 켠 뒤에 남긴다.
    fun report() {
        val merged: List<PullRequest> = pullRequestRepository.findMergedAfterReview(Instant.now(clock).minus(WINDOW))
        if (merged.isEmpty()) return
        val restoredAt: Instant? = restorationRepository.findLast()
        merged.forEach {
            try {
                report(it, restoredAt)
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                // 1분마다 되풀이될 수 있어 stack trace는 남기지 않는다.
                log.warn("병합된 PR에 리뷰 결과를 남기지 못했다. 나중에 다시 한다: task={}, pr={}, {}", it.taskId.value, it.number, e.toString())
            }
        }
    }

    // 값싼 것부터 본다. 이미 남긴 PR은 하루 동안 1분마다 다시 보므로 앞에서 끝낸다.
    private fun report(pullRequest: PullRequest, restoredAt: Instant?) {
        val fixes: List<TaskFix> = taskFixReader.findAll(pullRequest.taskId)
        val review: TaskFix = fixes.lastOrNull { isFinished(it) } ?: return
        val finishedAt: Instant = checkNotNull(review.finishedAt)
        // 백업에서 되살리기 전에 끝난 리뷰는 알렸는지 알 수 없다. 되살린 DB에는 백업한 뒤에 단 댓글이 없다.
        if (restoredAt?.isAfter(finishedAt) == true) return
        val task: Task = taskReader.read(pullRequest.taskId)
        val key: String = VerdictWriter.replyKeyOf(task, "${review.reviewKey} after merge")
        if (replyRepository.find(Reply.idFor(key)) != null) return
        val projectId: ProjectId = task.projectId ?: return
        // 리뷰하는 중이면 끝난 뒤에 본다. 시작하지 않은 리뷰는 PullRequestTracker가 그만둔다.
        if (task.status !in AutoMerger.RESTING) return
        // 지금 PR을 리뷰하지 않는 프로젝트에는 댓글도 달지 않는다. 하루 안에 다시 맡기면 그때 남긴다.
        // 설정을 저장한 때로는 가리지 않는다. 서버도 그때를 바꾼다(MergeWatcher가 자동 병합을 멈출 때). 그것으로 가리면 그전에 병합된 PR의 결과를 잃는다.
        if (autoMergeRepository.findPolicy(projectId).mode == ReviewMode.OFF) return
        // ADE가 병합한 PR은 사람이 리뷰 결과를 보기 전에 병합한 것이 아니다. 알릴 것은 병합하기 전이나 병합하면서 알린다(VerdictWriter.approvedToMerge, MergeSender.finish).
        if (autoMergeRepository.find(task.id)?.status == AutoMergeStatus.MERGED) return
        if (isTold(task, pullRequest.number, review, finishedAt)) return
        // 그만둔 것도 센다. 병합돼 시작하지 못한 리뷰다.
        val isFollowed: Boolean = fixes.any { it.number > review.number && it.cause is FixCause.MergeReview }
        val body: String = verdictWriter.afterMerge(task, review, pullRequest.headCommit, isFixed = fixes.isFixedAfter(review), isFollowed)
        transactionTemplate.executeWithoutResult { replyRepository.appendIfAbsent(Reply.once(key, task.repository, pullRequest.number, body, Instant.now(clock))) }
        log.info("병합된 PR에 알리지 못한 리뷰 결과를 남긴다: task={}, pr={}, 리뷰={}, 결과={}", task.id.value, pullRequest.number, review.number, review.result)
    }

    // 리뷰어가 판정까지 적은 리뷰. 그만뒀거나 끝내지 못한 리뷰에는 남길 결과가 없다.
    private fun isFinished(fix: TaskFix): Boolean =
        fix.cause is FixCause.MergeReview && fix.finishedAt != null && !fix.report.isNullOrBlank() && !fix.isReviewUnfinished && fix.result in VERDICTS

    // 이 리뷰의 글을 이 PR에 알렸는지. 달려고 적어 두기만 한 댓글도 센다.
    // 알리는 곳마다 댓글의 이름(Reply.once)이 다르고 이름 없이 다는 곳도 있어(FindingsReporter.hold), 이름으로는 찾지 못한다.
    private fun isTold(task: Task, number: Int, review: TaskFix, finishedAt: Instant): Boolean {
        // 병합할지 물으며 보인 리뷰는 질문에 적혀 있다(Inquiry.told). 묻는 글은 여러 리뷰를 이어 붙여 고치고 길면 잘라 적어, 글로는 찾지 못할 수 있다.
        // 댓글 없이 답만 적어 둔 것(AutoMerger.accept)은 알린 것이 아니다.
        if (inquiryRepository.findAll(InquirySubject.OfTask(task.id)).any { review.reviewKey in it.told && replyRepository.findQuestion(it) != null }) return true
        // 그 밖에는 리뷰어의 글을 사람을 부르지 않게 고쳐(PullRequestWriter.quote) 그대로 적는다. 다른 이유로 넘기며 리뷰어의 글을 적지 않은 댓글은 알린 것이 아니다.
        // 리뷰가 끝난 뒤에 적은 댓글만 본다. 앞의 리뷰가 같은 글을 적었을 수 있다.
        // 앞부분을 길게 견준다. 짧으면 같은 commit을 다시 리뷰한 글과 머리말이 겹친다. 지적은 1만 자까지만 적는 곳이 있어(PullRequestWriter.openFindings) 전체를 견주지는 않는다.
        val excerpt: String = pullRequestWriter.quote(review.report).take(EXCERPT_LENGTH).dropLastWhile { it.isHighSurrogate() }.trim()
        return excerpt.isNotEmpty() && replyRepository.findAll(task.repository, number, finishedAt).any { excerpt in it.body }
    }

    companion object {
        // 병합된 지 이만큼 지난 PR은 보지 않는다. 달지 못한 댓글을 그만두는 때(Reply.GIVE_UP_AFTER)와 같다.
        private val WINDOW: Duration = Duration.ofDays(1)

        private val VERDICTS: Set<FixResult> = setOf(FixResult.APPROVED, FixResult.ESCALATED, FixResult.RETURNED, FixResult.HELD)

        // 리뷰어의 글에서 견주는 앞부분의 길이.
        private const val EXCERPT_LENGTH = 2_000
    }
}
