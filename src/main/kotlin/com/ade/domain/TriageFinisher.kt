package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import com.ade.storage.IssueFlowRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.ResourceRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 분류의 끝을 저장한다. 사람이 답해야 하면 질문을 남기고, 아니면 결과를 댓글로 알린다. 이슈에 달 댓글도 같은 트랜잭션에 적어, 라벨이나 댓글이 빠지거나 두 번 달리지 않게 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class TriageFinisher(
    private val resourceRepository: ResourceRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val issueFlowRepository: IssueFlowRepository,
    private val goalRepository: GoalRepository,
    private val projectRepository: ProjectRepository,
    private val replyRepository: ReplyRepository,
    private val inquiryDesk: InquiryDesk,
    private val workOverlaps: WorkOverlaps,
    private val triageCommentWriter: TriageCommentWriter,
    private val outageWaiter: OutageWaiter,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // DB에 잠시 연결하지 못하면 기다렸다가 저장한다. 쓴 비용을 잃지 않게 한다.
    fun finish(claimed: ClaimedTriage, outcome: TriageOutcome) {
        val id: TriageId = claimed.triage.id
        // 저장됐는지 보기 전에 프로젝트를 잠근다. 먼저 읽으면, 잠금을 기다리는 사이에 접수한 작업이 이 트랜잭션에 보이지 않는다.
        outageWaiter.save(isSaved = { lockProject(claimed.triage).let { issueTriageRepository.find(id)?.status != TriageStatus.RUNNING } }) { save(claimed, outcome, Instant.now(clock)) }
    }

    private fun save(claimed: ClaimedTriage, outcome: TriageOutcome, now: Instant) {
        val id: TriageId = claimed.triage.id
        when (outcome) {
            is TriageOutcome.Classified -> {
                val obstacle: AskingObstacle? = lockAsking(claimed.triage)
                issueTriageRepository.complete(id, outcome.result, outcome.spending, now)
                when {
                    !outcome.result.decision.needsPerson -> comment(claimed.triage, triageCommentWriter.classified(outcome.result, claimed.triage.dropStaleCriteria(inquiryDesk.findAll(InquirySubject.Triage(id))), obstacle), now)
                    obstacle == null -> ask(claimed.triage, triageCommentWriter.question(outcome.result), triageCommentWriter.note(outcome.result, claimed.triage), outcome.result.grade)
                    // 되살려 활성화하면 다시 분류해 묻는다.
                    obstacle == AskingObstacle.ARCHIVED -> issueTriageRepository.closeAsked(id, IssueTriage.ARCHIVED, now)
                    else -> comment(claimed.triage, triageCommentWriter.notAsked(outcome.result, obstacle), now)
                }
            }
            is TriageOutcome.Failed -> {
                val asks: Boolean = lockAsking(claimed.triage) == null
                issueTriageRepository.fail(id, outcome.reason, outcome.spending, now)
                reportFailure(claimed.triage, asks, now)
            }
            is TriageOutcome.Dropped -> issueTriageRepository.close(id, outcome.reason, now)
            is TriageOutcome.Retry -> issueTriageRepository.postpone(id, outcome.reason, outcome.until, counts = true, outcome.spending, now)
            is TriageOutcome.Postponed -> {
                issueTriageRepository.postpone(id, outcome.reason, outcome.until, counts = false, outcome.spending, now)
                if (outcome.isLimit) {
                    issueTriageRepository.postponeProject(checkNotNull(claimed.triage.repository.projectId), outcome.reason, outcome.until)
                    resourceRepository.recordTriageLimit(claimed.assignment.reservation.resource.name, outcome.until)
                }
            }
        }
    }

    // 사람에게 물을 수 없는 이유. 물어도 되면 null이다. 작업을 접수하는 쪽(TaskSubmitter)과 설정을 끄는 쪽(IssueFlowWriter)은 물은 것을 거둔다. 둘 다 프로젝트를 잠그므로, 먼저 잠가 그쪽이 끝난 뒤에 본다.
    private fun lockAsking(triage: IssueTriage): AskingObstacle? {
        val projectId: ProjectId = checkNotNull(triage.repository.projectId)
        if (lockProject(triage)?.state == ProjectState.ARCHIVED) return AskingObstacle.ARCHIVED
        // 분류하는 사이에 껐다가 다시 켰어도 다시 분류하지 않는다.
        if (issueFlowRepository.findPolicy(projectId).since?.isAfter(triage.createdAt) != false) return AskingObstacle.TURNED_OFF
        val isStarted: Boolean = goalRepository.findByIssue(projectId, triage.issueNumber)?.status?.isEnded == false ||
            workOverlaps.findOpen(triage.repository, triage.issueNumber).any { it.kind == OverlapKind.TASK || it.kind == OverlapKind.PULL_REQUEST }
        return if (isStarted) AskingObstacle.STARTED else null
    }

    private fun lockProject(triage: IssueTriage): Project? = projectRepository.lock(checkNotNull(triage.repository.projectId))

    private fun reportFailure(triage: IssueTriage, asks: Boolean, now: Instant) =
        if (asks) ask(triage, triageCommentWriter.failedQuestion(), note = null) else comment(triage, triageCommentWriter.failed(), now)

    // grade는 질문의 댓글에 적은 등급이다. 분류하지 못해 묻는 것이면 없다.
    private fun ask(triage: IssueTriage, content: InquiryContent, note: String?, grade: MergeGrade? = null) {
        inquiryDesk.ask(InquiryDraft(InquirySubject.Triage(triage.id), triage.repository, triage.issueNumber, content, note = note, grade = grade))
    }

    // 이슈마다 하나만 단다.
    private fun comment(triage: IssueTriage, body: String, now: Instant) =
        replyRepository.appendIfAbsent(Reply.once("triage:${triage.id.value}", triage.repository, triage.issueNumber, body, now))

    // 서버가 끝을 저장하지 못한 채 멈춘 것을 다시 기다리게 한다. 새로 시작하기 전에, 분류하는 thread만 부른다.
    // 멈춘 것도 한 번 시도한 것으로 센다. 분류할 때마다 서버를 멈추게 하는 이슈일 수 있어, 정한 횟수에 닿으면 사람에게 알린다.
    fun releaseInterrupted() = issueTriageRepository.findRunning().forEach { triage ->
        transactionTemplate.executeWithoutResult {
            val asks: Boolean = lockAsking(triage) == null
            val now: Instant = Instant.now(clock)
            if (triage.attempts < IssueTriager.MAX_ATTEMPTS) {
                issueTriageRepository.release(triage.id, "분류하는 중에 서버가 멈췄습니다. 다시 분류합니다.", now.plus(RETRY_WAIT), now)
            } else {
                issueTriageRepository.giveUp(triage.id, "${IssueTriager.MAX_ATTEMPTS}번 시도했지만 끝내지 못했습니다. 마지막에는 분류하는 중에 서버가 멈췄습니다.", now)
                reportFailure(triage, asks, now)
            }
        }
    }

    companion object {
        private val RETRY_WAIT: Duration = Duration.ofMinutes(1)
    }
}

// 분류하고도 사람에게 묻지 않는 이유.
enum class AskingObstacle {
    // 이슈 자동 처리가 꺼져 있어 답해도 다시 분류하지 않는다.
    TURNED_OFF,

    // 분류하는 사이에 이미 작업이나 목표를 시작했다.
    STARTED,

    // 분류하는 사이에 프로젝트를 보관했다.
    ARCHIVED,
}
