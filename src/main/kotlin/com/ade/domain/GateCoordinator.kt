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
    private val outsideTalk: OutsideTalkReader,
    private val comments: PullRequestComments,
    private val github: PullRequests,
    private val checks: GateChecks,
    private val makers: DecisionMakers,
    private val sender: MergeSender,
    private val clock: Clock,
    private val transaction: org.springframework.transaction.support.TransactionTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    // 맡지 않은 PR에는 코드 실행이나 병합 없이 이유만 알린다. 같은 커밋의 다른 PR에 검사 결과를 덮어쓰지 않는다.
    fun explainSkipped(repository: TargetRepository, pull: OpenPullRequest) {
        val id = repository.projectId ?: return
        val settings = properties.reviewGates.singleOrNull { it.project == id.value && it.branch == repository.baseBranch } ?: return
        val head = pull.headSha?.takeIf { it.isNotBlank() } ?: return
        val (key, result) = when {
            !pull.isFromSameRepository -> "fork" to ReviewDecision.blocked("포크의 코드를 실행하지 않습니다. 관리자가 확인해 주세요.")
            pull.isDraft -> "draft" to ReviewDecision.waiting("초안입니다. 리뷰 준비가 끝나면 초안을 해제하세요.")
            else -> "reserved" to ReviewDecision.blocked("ADE 작업 기록이 없습니다. ade/ 이외의 브랜치를 사용하세요.")
        }
        try {
            val project = checkNotNull(projects.find(id))
            val context = GateContext(project.repository.id, pull.number, head, repository.baseBranch, pull.baseSha.orEmpty(),
                policies.findPolicy(id).version, settings, checkNotNull(properties.app.id))
            if (checks.shared(repository.ref, context)) return
            val entry = GateEntry(key, GateRecord(context, pull.openedAt, 0, result), false, null)
            checks.publish(repository.ref, entry)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("리뷰 보류 사유 게시 실패: project={}, pr={}, {}", id.value, pull.number, e.toString())
        }
    }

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
            val context = context(candidate, settings)
            val before = lock.locking {
                gates.latest(task.id)?.takeIf { !it.record.closed && it.record.context == context }
                    ?: gates.append(task.id, begin(candidate, context), Instant.now(clock))
            }
            val record = try {
                evaluate(candidate, settings, before.record)
            } catch (e: Exception) {
                rethrowIfInterrupted(e)
                gates.mark(before.id, "GitHub 상태를 확인하지 못했습니다. 앱 권한과 연결을 확인하세요.")
                if (strict) alert(candidate, before.record, "GitHub 상태 조회 실패")
                throw e
            }
            val entry = lock.locking {
                if (gates.latest(task.id)?.id != before.id) null
                else if (before.record == record) before else gates.append(task.id, record, Instant.now(clock))
            } ?: return strict
            if (strict) {
                if (!record.result.allowed && !record.result.needsApproval) alert(candidate, record, record.result.reason)
                report(candidate, record)
            }
            if (!entry.published || record.result.allowed && !checks.confirmed(task.repository, entry)) {
                try {
                    // 검사 결과는 PR이 아닌 커밋에 연결됩니다. 대기와 보류 판정에도 같은 제한을 적용합니다.
                    if (checks.shared(task.repository, context)) return strict
                    checks.publish(task.repository, entry)
                    gates.mark(entry.id, null)
                } catch (e: Exception) {
                    gates.mark(entry.id, "GitHub 검사 게시 실패. 앱의 Checks 쓰기 권한과 연결을 확인하세요.")
                    if (strict) alert(candidate, record, "GitHub 검사 게시 실패")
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

    private fun context(c: MergeCandidate, settings: ReviewGate): GateContext = with(c) {
        val repo = checkNotNull(projects.find(projectId)).repository
        GateContext(repo.id, number, head, now.baseBranch.orEmpty(), now.baseSha.orEmpty(), policy.version, settings, checkNotNull(properties.app.id))
    }

    private fun begin(c: MergeCandidate, ctx: GateContext) =
        GateRecord(ctx, Instant.now(clock), c.task.fixNumber, ReviewDecision.waiting("현재 PR의 상태를 확인합니다."))

    private fun evaluate(c: MergeCandidate, settings: ReviewGate, previous: GateRecord): GateRecord = with(c) {
        val ctx = context(c, settings)
        if (ctx != previous.context) return begin(c, ctx)
        val talk = comments.read(repository, number)
        // 새 커밋을 올린 뒤 이전 승인을 철회할 수도 있습니다. 병합 자격은 아래에서 현재 커밋으로 제한합니다.
        val decisions = talk.reviews.filter { it.author.id == settings.approverId }
        val dismissals = if (decisions.any { it.verdict == ReviewState.DISMISSED }) checks.dismissals(repository, number) else emptyMap()
        val seed = previous.copy(githubReviews = decisions.map { GateReview.from(it, dismissals) })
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
        val matching = all.filter {
            val cause = it.cause as? FixCause.MergeReview
            it.headCommit == head && cause != null && cause.reviewer == policy.reviewer && cause.isAgainst(task)
        }
        val reviews = matching.filter { it.number > seed.afterFix }
        if (settings.mode == GateMode.OBSERVE && reviews.isEmpty() && matching.lastOrNull()?.finishedAt != null) {
            return wait("관찰을 시작하기 전의 리뷰입니다. 재검토를 요청하거나 새 커밋을 올려 주세요.").let {
                it.copy(result = it.result.copy(review = GateStatus.ACTION_REQUIRED, policy = GateStatus.ACTION_REQUIRED))
            }
        }
        val files = github.findChanges(repository, ctx.branch, head)
        val lastReview = reviews.lastOrNull()
        val manual = pullRequest.personCommits > 0 || (task.kind != TaskKind.REVIEW && github.countPersonMerges(repository, number) > 0)
        val initial = ReviewDecision.of(policy, files, reviews, false, manual)
        val current = seed.copy(result = initial, reviewNumber = lastReview?.number, ci = ci.run, approval = null, owner = null, decision = null)
        if (initial.review == GateStatus.QUEUED) {
            judge.findReviewerProblem(c, all)?.let { return current.copy(result = ReviewDecision.blocked(it.reason)) }
        }
        // 같은 커밋의 재검토도 새 리뷰를 시작한다. 이미 시작한 리뷰보다 오래된 요청은 다시 쓰지 않는다.
        if (task.kind == TaskKind.REVIEW && lastReview?.finishedAt != null && lastReview.result != FixResult.RETURNED &&
            task.status == TaskStatus.PR_OPENED && settings.mode == GateMode.ENFORCE) {
            val discussion = outsideTalk.read(c)
            val request = discussion.findRequest(lastReview.createdAt)
            if (request != null && discussion.isDecisive(request) && !request.author.isBot) {
                judge.findReviewerProblem(c, all)?.let { return current.copy(result = ReviewDecision.blocked(it.reason)) }
                return current.copy(result = ReviewDecision.waiting("새 요청에 따라 다시 리뷰합니다.").copy(startReview = true))
            }
        }
        if (initial.review != GateStatus.SUCCESS) return current
        val finished = checkNotNull(lastReview?.finishedAt)
        if (all.any { it.number > lastReview.number }) return block("리뷰 이후 작업이 변경됐습니다.").copy(afterFix = task.fixNumber)
        if (task.status != TaskStatus.PR_OPENED || task.cancelRequested) return wait("작업 상태를 확인하세요.")
        fun hold(reason: String) = current.copy(result = initial.copy(policy = GateStatus.ACTION_REQUIRED, reason = reason, needsApproval = false))
        if (talk.verdicts.any { it.verdict == ReviewState.CHANGES_REQUESTED }) return hold("GitHub의 수정 요청이 남았습니다.")
        if (inquiries.findAll(InquirySubject.OfTask(task.id)).any { it.isOpen }) return hold("답변을 기다리는 질문이 있습니다.")
        if (talk.remarks.any { it.author.trusted && !it.author.isServer && it.isRequest && it.writtenAt > finished }) return hold("리뷰 뒤에 새 작업 요청이 있습니다.")
        if (settings.mode == GateMode.ENFORCE) {
            for (review in reviews.drop(reviews.indexOfLast { !it.isDeepReview })) {
                val sent = replies.find(Reply.idFor(reportKey(review)))
                if (sent?.sentAt == null) {
                    return hold(if (sent?.isGivenUp(Instant.now(clock)) == true) "리뷰 댓글 게시 실패. 권한을 확인하고 재검토를 요청하세요." else "리뷰 댓글이 게시되기를 기다립니다.")
                }
            }
        }
        if (checks.shared(repository, ctx)) return hold("같은 커밋을 쓰는 다른 열린 PR이 있습니다.")
        val base = judge.compareToBase(c)
        if (base.baseCommit != ctx.base || base.behind != 0) return hold("최신 기준 브랜치를 반영해 주세요.")
        judge.findBaseProblem(c, base)?.let { return hold(it.reason) }
        if (settings.mode == GateMode.ENFORCE && !checks.protectedByRules(repository, ctx)) return hold("GitHub 필수 검사와 업데이트 제한 규칙을 확인하세요.")
        val decider = makers.find(projectId, repository, policy)
        val latest = talk.remarks.filter { it.author.trusted && !it.author.isServer && it.writtenAt > finished }.maxOfOrNull { it.writtenAt }
        val owner = settings.approverId.takeIf {
            (initial.needsApproval || latest != null) && settings.allowOwnerApproval && it == properties.app.operatorId && it == now.authorId &&
                !now.isByBot && decider.equals(now.author, true) && decider.equals(checkNotNull(projects.find(projectId)).repository.name.substringBefore('/'), true) &&
                projects.findMembers(projectId).singleOrNull().equals(decider, true)
        }
        val decision = seed.decision?.takeIf { it.actor == owner && it.at > (latest ?: finished) && seed.reviewNumber == current.reviewNumber && seed.ci == ci.run }
        val approved = talk.verdicts.singleOrNull {
            it.author.id == settings.approverId && it.author.trusted && !it.author.isBot && it.author.login.equals(decider, true) &&
                it.author.id != now.authorId && it.verdict == ReviewState.APPROVED && it.review?.commit == head &&
                it.writtenAt > finished && it.writtenAt > seed.since && (latest == null || it.writtenAt >= latest)
        }
        val result = ReviewDecision.of(policy, files, reviews, approved != null || decision?.approved == true, manual || latest != null)
        current.copy(result = result, owner = owner, decision = decision, approval = approved?.url)
    }

    private fun alert(c: MergeCandidate, record: GateRecord, reason: String) {
        if (record.since.plusSeconds(1800) > Instant.now(clock)) return
        val key = "gate-wait:${c.task.id.value}:${record.since}"
        transaction.executeWithoutResult {
            replies.appendIfAbsent(Reply.once(key, c.repository, c.number, "필수 검사를 30분 이상 기다렸습니다. $reason", Instant.now(clock)))
        }
    }

    private fun reportKey(review: TaskFix) = "gate:${review.taskId.value}:${review.number}"

    private fun report(c: MergeCandidate, record: GateRecord) {
        val number = record.reviewNumber ?: return
        val review = fixes.findAll(c.task.id).find { it.number == number && it.finishedAt != null && it.headCommit == c.head } ?: return
        val body = "## ADE 독립 리뷰 · ${c.head.take(10)}\n\n${writer.quote(review.report)}"
        transaction.executeWithoutResult {
            replies.appendIfAbsent(Reply.once(reportKey(review), c.repository, c.number, body, Instant.now(clock)))
        }
    }

    private fun proceed(c: MergeCandidate, entry: GateEntry) = with(c) {
        val record = entry.record
        val result = record.result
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
