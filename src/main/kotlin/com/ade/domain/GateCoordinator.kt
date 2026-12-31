package com.ade.domain

import com.ade.AdeProperties
import com.ade.ConditionalOnWorker
import com.ade.storage.*
import java.time.Clock
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

@Component
@ConditionalOnWorker
class GateCoordinator(
    private val properties: AdeProperties,
    private val gates: ReviewGateRepository,
    private val projects: ProjectRepository,
    private val pulls: PullRequestRepository,
    private val policies: AutoMergeRepository,
    private val inquiries: InquiryRepository,
    private val replies: ReplyRepository,
    private val writer: PullRequestWriter,
    private val lock: AutoMergeLock,
    private val judge: AutoMergeJudge,
    private val fixes: TaskFixReader,
    private val starter: FixStarter,
    private val comments: PullRequestComments,
    private val github: PullRequests,
    private val checks: GateChecks,
    private val makers: DecisionMakers,
    private val sender: MergeSender,
    private val clock: Clock,
    private val transaction: org.springframework.transaction.support.TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun close(task: Task, now: PullRequestSnapshot) {
        if (properties.reviewGates.none { it.project == task.projectId?.value }) return
        lock.locking {
            val old = gates.latest(task.id)?.record ?: return@locking
            if (old.closed) return@locking
            val result = ReviewDecision(GateStatus.CANCELLED, GateStatus.CANCELLED, "PR이 종료됐습니다. ${now.state}")
            gates.append(task.id, old.copy(result = result, closed = true, owner = null), Instant.now(clock))
        }
    }

    // 강제 적용한 프로젝트는 아래에서만 병합한다. 관찰 중에는 기존 흐름을 계속한다.
    fun advance(task: Task, now: PullRequestSnapshot): Boolean {
        val project = task.projectId ?: return false
        val settings = properties.reviewGates.singleOrNull { it.project == project.value } ?: return false
        val strict = settings.mode == GateMode.ENFORCE
        try {
            val policy = policies.findPolicy(project)
            if (policy.mode == ReviewMode.OFF) return strict
            val candidate = MergeCandidate(task, project, checkNotNull(pulls.find(task.id)), now, policy, policies.find(task.id))
            if (sender.isSent(candidate) || candidate.last?.status == AutoMergeStatus.MERGED) return strict
            val before = gates.latest(task.id)
            val record = try {
                evaluate(candidate, settings, before?.record)
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                before?.let { gates.mark(it.id, "GitHub 상태를 확인하지 못했습니다. 앱 권한과 연결을 확인하세요.") }
                throw e
            }
            val entry = lock.locking {
                if (gates.latest(task.id)?.id != before?.id) null
                else if (before?.record == record) before else gates.append(task.id, record, Instant.now(clock))
            } ?: return strict
            if (!entry.published || record.result.allowed && !checks.confirmed(task.repository, entry)) {
                try {
                    checks.publish(task.repository, entry)
                    gates.mark(entry.id, null)
                } catch (e: Exception) {
                    gates.mark(entry.id, "GitHub 검사 게시 실패. 앱의 Checks 쓰기 권한과 연결을 확인하세요.")
                    throw e
                }
            }
            if (strict) proceed(candidate, entry)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("필수 검사 확인 실패: task={}, {}", task.id.value, e.toString())
        }
        return strict
    }

    private fun evaluate(c: MergeCandidate, settings: ReviewGate, previous: GateRecord?): GateRecord = with(c) {
        val repo = checkNotNull(projects.find(projectId)).repository
        val ctx = GateContext(repo.id, number, head, now.baseBranch.orEmpty(), now.baseSha.orEmpty(), policy.version, settings, checkNotNull(properties.app.id))
        val seed = previous?.takeIf { !it.closed && it.context == ctx }
            ?: GateRecord(ctx, Instant.now(clock), task.fixNumber, ReviewDecision.waiting("독립 리뷰를 기다립니다."))
        fun wait(reason: String) = seed.copy(result = ReviewDecision.waiting(reason), decision = null, owner = null, approval = null)
        fun block(reason: String) = wait(reason).copy(result = ReviewDecision.blocked(reason))
        if (now.state != PullRequestState.OPEN || ctx.base.isBlank() || ctx.branch != settings.branch || task.baseBranch != ctx.branch) return block("기준 브랜치를 확인하세요.")
        if (now.isDraft) return wait("초안입니다.")
        if (now.conflicted == true) return block("충돌을 해결해 주세요.")
        if (settings.mode == GateMode.ENFORCE && policy.modeOutsideGoal != ReviewMode.MERGE) return block("모든 PR의 병합을 맡겨야 합니다.")
        val ci = checks.ci(repository, ctx) ?: return wait("현재 PR의 CI 실행을 기다립니다.")
        if (!ci.complete) return wait("CI를 진행합니다.").copy(ci = ci.run)
        if (!ci.passed) return block("필수 CI 작업이 실패했거나 누락됐습니다.").copy(ci = ci.run)
        judge.findUnready(c)?.let { return wait(it.reason) }
        val all = fixes.findAll(task.id)
        val reviews = all.filter {
            val cause = it.cause as? FixCause.MergeReview
            it.number > seed.afterFix && it.headCommit == head && cause != null && cause.reviewer == policy.reviewer && cause.isAgainst(task)
        }
        val files = github.findChanges(repository, ctx.branch, head)
        val lastReview = reviews.lastOrNull()
        val manual = pullRequest.personCommits > 0 || (task.kind != TaskKind.REVIEW && github.countPersonMerges(repository, number) > 0)
        val initial = ReviewDecision.of(policy, files, reviews, false, manual)
        val current = seed.copy(result = initial, reviewNumber = lastReview?.number, ci = ci.run, approval = null, owner = null, decision = null)
        if (initial.review == GateStatus.QUEUED) {
            judge.findReviewerProblem(c, all)?.let { return current.copy(result = ReviewDecision.blocked(it.reason)) }
        }
        if (initial.review != GateStatus.SUCCESS) return current
        val finished = checkNotNull(lastReview?.finishedAt)
        if (all.any { it.number > lastReview.number }) return block("리뷰 이후 작업이 변경됐습니다.").copy(afterFix = task.fixNumber)
        if (task.status != TaskStatus.PR_OPENED || task.cancelRequested) return wait("작업 상태를 확인하세요.")
        val talk = comments.read(repository, number)
        fun hold(reason: String) = current.copy(result = initial.copy(policy = GateStatus.ACTION_REQUIRED, reason = reason, needsApproval = false))
        if (talk.verdicts.any { it.verdict == ReviewState.CHANGES_REQUESTED }) return hold("GitHub의 수정 요청이 남았습니다.")
        if (inquiries.findAll(InquirySubject.OfTask(task.id)).any { it.isOpen }) return hold("답변을 기다리는 질문이 있습니다.")
        if (talk.remarks.any { it.author.trusted && !it.author.isServer && it.isRequest && it.writtenAt > finished }) return hold("리뷰 뒤에 새 작업 요청이 있습니다.")
        if (checks.shared(repository, ctx)) return hold("같은 커밋을 쓰는 다른 열린 PR이 있습니다.")
        val base = judge.compareToBase(c)
        if (base.baseCommit != ctx.base || base.behind != 0) return hold("최신 기준 브랜치를 반영해 주세요.")
        judge.findBaseProblem(c, base)?.let { return hold(it.reason) }
        if (settings.mode == GateMode.ENFORCE && !checks.protectedByRules(repository, ctx)) return hold("GitHub 필수 검사와 업데이트 제한 규칙을 확인하세요.")
        val decider = makers.find(projectId, repository, policy)
        val owner = settings.approverId.takeIf {
            initial.needsApproval && settings.allowOwnerApproval && it == properties.app.operatorId && it == now.authorId &&
                !now.isByBot && decider.equals(now.author, true) && decider.equals(repo.name.substringBefore('/'), true) &&
                projects.findMembers(projectId).singleOrNull().equals(decider, true)
        }
        val decision = seed.decision?.takeIf { it.actor == owner && it.at > finished && seed.reviewNumber == current.reviewNumber && seed.ci == ci.run }
        val approved = talk.verdicts.singleOrNull {
            it.author.id == settings.approverId && it.author.trusted && !it.author.isBot && it.author.login.equals(decider, true) &&
                it.author.id != now.authorId && it.verdict == ReviewState.APPROVED && it.review?.commit == head &&
                it.writtenAt > finished && it.writtenAt > seed.since
        }
        val acceptedAt = approved?.writtenAt ?: decision?.takeIf { it.approved }?.at ?: finished
        if (talk.remarks.any { it.author.trusted && !it.author.isServer && it.writtenAt > acceptedAt }) return hold("리뷰 뒤에 의견이 추가됐습니다. 다시 확인하세요.")
        val result = ReviewDecision.of(policy, files, reviews, approved != null || decision?.approved == true, manual)
        current.copy(result = result, owner = owner, decision = decision, approval = approved?.url)
    }

    private fun proceed(c: MergeCandidate, entry: GateEntry) = with(c) {
        val record = entry.record
        val result = record.result
        val review = record.reviewNumber?.let { n -> fixes.findAll(task.id).find { it.number == n } }
        if (record.since.plusSeconds(1800) <= Instant.now(clock) && !result.allowed && !result.needsApproval) {
            transaction.executeWithoutResult { replies.appendIfAbsent(Reply.once("gate-wait:${task.id.value}:${record.since}", repository, number, "필수 검사를 30분 이상 기다렸습니다. ${result.reason}", Instant.now(clock))) }
        }
        if (review?.finishedAt != null) {
            val body = "## ADE 독립 리뷰 · ${head.take(10)}\n\n${writer.quote(review.report)}\n\n${result.reason}"
            transaction.executeWithoutResult { replies.appendIfAbsent(Reply.once("gate:${task.id.value}:${review.number}", repository, number, body, Instant.now(clock))) }
        }
        if (task.status != TaskStatus.PR_OPENED) return@with
        if (!result.allowed) {
            if (result.startReview) {
                starter.start(task, head, FixCause.MergeReview(checkNotNull(policy.reviewer), task.baseBranch.takeIf { task.kind == TaskKind.REVIEW }, result.deepFor))
            }
            return@with
        }
        if (now.mergeability != Mergeability.READY || policies.hasOtherActive(projectId, task.id)) return@with
        val message = if (task.kind == TaskKind.REVIEW) writer.outsideMergeMessage(task, policy.reviewer, null) else writer.mergeMessage(task, policy.reviewer)
        sender.merge(c, message, verifyGate = {
            val fresh = github.read(repository, number)
            val updated = MergeCandidate(task, projectId, pullRequest, fresh, policy, last)
            gates.latest(task.id)?.id == entry.id && fresh.mergeability == Mergeability.READY &&
                evaluate(updated, record.context.settings, record) == record && checks.confirmed(repository, entry)
        }) { it == policy && it.modeOutsideGoal == ReviewMode.MERGE }?.let { sender.save(c, AutoMergeStatus.WAITING, it.reason) }
        Unit
    }
}
