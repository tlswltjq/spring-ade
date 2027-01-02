package com.ade.domain

import com.ade.AdeProperties
import com.ade.storage.AutoMergeRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.ReviewGateRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

@Component
class GateDesk(
    private val gates: ReviewGateRepository,
    private val properties: AdeProperties,
    private val pulls: PullRequestRepository,
    private val policies: AutoMergeRepository,
    private val lock: AutoMergeLock,
    private val clock: Clock,
) {
    fun read(id: TaskId, viewer: Viewer?): GateView? {
        val entry = gates.latest(id) ?: return null
        val record = entry.record
        val settings = record.context.settings
        val mayDecide = viewer != null && viewer.gitHubUserId == record.owner && record.owner == properties.app.operatorId &&
            settings.allowOwnerApproval && settings.mode == GateMode.ENFORCE && settings in properties.reviewGates &&
            !record.closed && record.result.review == GateStatus.SUCCESS &&
            (record.result.needsApproval && entry.published || record.decision?.approved == true)
        return GateView(entry, mayDecide)
    }

    fun decide(id: TaskId, viewer: Viewer?, token: String, approve: Boolean, reason: String) = lock.locking {
        val view = read(id, viewer) ?: throw ProjectChangedException()
        val record = view.entry.record
        val ctx = record.context
        val pr = pulls.find(id) ?: throw ProjectChangedException()
        if (!view.mayDecide || token != view.entry.id || approve == (record.decision?.approved == true) ||
            pr.state != PullRequestState.OPEN || pr.headCommit != ctx.head || pr.number != ctx.number ||
            policies.findPolicy(ProjectId(ctx.settings.project)).version != ctx.version) throw ProjectChangedException()
        if (reason.isBlank() || reason.length > 1000) throw SettingsRejectedException("사유를 1~1000자로 입력하세요.")
        val now = Instant.now(clock)
        val result = record.result.copy(policy = GateStatus.QUEUED, reason = if (approve) "승인을 다시 확인합니다." else "승인이 철회됐습니다.")
        gates.append(id, record.copy(result = result, decision = GateDecision(checkNotNull(viewer).gitHubUserId, approve, reason.trim(), now)), now)
        Unit
    }
}

class GateView(val entry: GateEntry, val mayDecide: Boolean)
