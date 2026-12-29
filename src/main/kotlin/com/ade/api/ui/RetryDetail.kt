package com.ade.api.ui

import com.ade.domain.AttemptRecord
import com.ade.domain.FailureCause
import com.ade.domain.FixCause
import com.ade.domain.GitHubSite
import com.ade.domain.OverlapKind
import com.ade.domain.PriorTask
import com.ade.domain.ProjectHold
import com.ade.domain.RetryFollower
import com.ade.domain.RetryPreview
import com.ade.domain.RetryStart
import com.ade.domain.Task
import com.ade.domain.TaskDetail
import com.ade.domain.TaskKind
import com.ade.domain.WorkOverlap
import java.math.BigDecimal

// 다시 시도하기 전에 보여 줄 비용과 영향. 화면은 여기의 글을 그대로 쓴다.
class RetryDetail(
    // 지금까지 모든 시도에서 쓴 추정 비용. 다시 맡겨도 지워지지 않는다.
    val spent: String,
    val limit: String,
    val start: String,
    // 바로 시작하지 않거나 끝내지 못하면 그 까닭.
    val holds: List<String>,
    // 같은 이슈에 맡긴 다른 일.
    val others: List<OverlapRow>,
    val followers: List<RetryFollowerLink>,
    // 보여 주지 않은 뒤의 작업의 수.
    val more: Int,
    // 속한 Goal에서 빠지면 그 말.
    val goal: String?,
) {
    companion object {
        private const val MAX_FOLLOWERS = 5

        fun of(detail: TaskDetail, site: GitHubSite): RetryDetail? {
            val preview: RetryPreview = detail.retry ?: return null
            return RetryDetail(
                spent = spentOf(detail.history.attempts),
                limit = limitOf(preview),
                start = startOf(preview.start, detail),
                holds = listOfNotNull(
                    "프로젝트를 멈춰 두어, 다시 시작한 뒤에 실행합니다.".takeIf { detail.hold == ProjectHold.PAUSED },
                    "속한 목표가 상한에 닿았거나 바뀐 지시에 맞추는 중이라, 목표를 이어 갈 때 실행합니다.".takeIf { preview.waitsForGoal },
                ) + preview.after.map { afterOf(it) } + listOfNotNull(
                    preview.refusedAgent?.takeIf { !preview.start.keepsResult }?.let { "맡긴 에이전트($it)에 코드를 고칠 도구가 없어 그대로는 또 실패합니다. 에이전트에 Edit과 Write를 더한 뒤 다시 시도합니다." },
                    "맡을 에이전트가 등록되어 있지 않아, 등록한 뒤에 실행합니다.".takeIf { preview.isAgentMissing && !preview.start.keepsResult },
                ),
                others = preview.others.map { otherOf(it, detail.history.task, site) },
                followers = preview.followers.take(MAX_FOLLOWERS).map { RetryFollowerLink.of(it) },
                more = maxOf(preview.followers.size - MAX_FOLLOWERS, 0),
                goal = "속한 목표가 끝나, 따로 맡긴 작업이 됩니다. 목표의 상한을 따르지 않고 여기서 쓴 비용도 목표에 세지 않습니다. 목표의 PR만 자동 병합하는 프로젝트면 PR을 직접 병합해야 합니다.".takeIf { preview.leavesGoal },
            )
        }

        private fun spentOf(attempts: List<AttemptRecord>): String {
            val total: UsageTotal? = UsageTotal.of(attempts)
            return when {
                total?.cost != null -> listOfNotNull("${total.cost} (추정).", total.note).joinToString(" ")
                total == null && attempts.all { UsageTotal.isCounted(it) } -> "아직 쓴 것이 없습니다."
                else -> "쓴 비용을 알 수 없습니다."
            }
        }

        private fun limitOf(preview: RetryPreview): String = listOfNotNull(
            if (preview.isLimitedByGoal) "${usd(preview.usableUsd.max(BigDecimal.ZERO))} (추정). 속한 목표에 남은 비용입니다." else "${usd(preview.limitUsd)} (추정). 앞에서 쓴 것과 따로 새로 셉니다.",
            preview.runLimitUsd?.let { "한 번 실행할 때는 에이전트의 상한에 따라 많아야 ${usd(it)}까지 씁니다." },
        ).joinToString(" ")

        private fun startOf(start: RetryStart, detail: TaskDetail): String {
            val task: Task = detail.history.task
            val cause: FixCause? = detail.fixes.find { it.number == task.fixNumber }?.cause
            return when (start) {
                RetryStart.RESULT ->
                    if (task.kind == TaskKind.PLAN || cause is FixCause.MergeReview) "에이전트가 끝낸 결과가 남아 있어, 다시 실행하지 않고 그 결과를 씁니다."
                    else "에이전트가 끝낸 결과가 남아 있어 검증부터 합니다. 통과하면 에이전트를 다시 실행하지 않습니다."
                RetryStart.QUESTION -> "에이전트가 물은 것이 있어, 다시 실행하기 전에 그 질문에 답해야 합니다."
                RetryStart.MOVED -> "그사이 PR에 다른 커밋이 더해져, 에이전트를 실행하지 않고 고치기를 그만둡니다. PR은 그대로 열려 있습니다."
                RetryStart.CHANGES -> "에이전트가 앞에서 고친 것에 이어서 합니다. 그사이 코드가 바뀌어 이어 쓸 수 없으면 처음부터 합니다. 시작할 때 정합니다."
                RetryStart.ANEW -> when {
                    cause is FixCause.Conflict -> "열린 PR에서 에이전트를 다시 실행합니다. 이미 충돌이 없어졌으면 실행하지 않고 끝냅니다."
                    cause != null -> "열린 PR에서 에이전트를 다시 실행합니다."
                    task.failureCause == FailureCause.RESTORED -> "이미 연 PR이 있는지 먼저 찾습니다. 있으면 그 PR을 잇고, 없으면 에이전트를 처음부터 다시 실행합니다."
                    else -> "에이전트를 처음부터 다시 실행합니다."
                }
                RetryStart.UNKNOWN -> "남은 결과에서 이어 갈지 처음부터 할지는 시작할 때 정합니다."
            }
        }

        private fun afterOf(prior: PriorTask): String {
            val label: String = PriorTaskLink.of(prior).label
            return if (prior.isStopped) "선행 작업($label)도 멈춰 있어, 그 작업을 이어 가기 전에는 시작하지 않습니다." else "선행 작업($label)이 끝난 뒤에 시작합니다."
        }

        private fun otherOf(other: WorkOverlap, task: Task, site: GitHubSite): OverlapRow {
            // 같은 이슈와 범위에는 진행 중인 작업이 하나뿐이다(TaskRetrier).
            val isRefused: Boolean = other.isActive && other.scopes == setOf(task.scope)
            val note: String = when {
                isRefused -> "같은 일을 하고 있어, 끝나기 전에는 다시 시도할 수 없습니다."
                other.kind == OverlapKind.PULL_REQUEST -> "열려 있습니다."
                other.kind == OverlapKind.MERGED -> "이미 병합됐습니다."
                other.kind == OverlapKind.PROPOSALS -> "검토하지 않은 제안이 있습니다."
                else -> "아직 끝나지 않았습니다."
            }
            return OverlapRow.of(other, task.repo, site).let { OverlapRow(it.id, it.label, it.href, it.isExternal, note) }
        }
    }
}

class RetryFollowerLink(
    val id: String,
    val label: String,
    // 지금은 다른 작업을 기다리면 그 말.
    val note: String?,
) {
    companion object {
        fun of(follower: RetryFollower) = with(follower.task) {
            RetryFollowerLink(id.value, listOfNotNull("#$issueNumber", scope).joinToString(" "), "지금은 멈춘 다른 작업을 기다립니다. 다시 시도하면 이 작업을 기다립니다.".takeIf { follower.moves })
        }
    }
}
