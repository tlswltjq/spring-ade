package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ReplyRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// Goal을 DONE으로 끝내고, 그 이슈에 결과를 적어 사용자에게 알린다. 부르는 쪽이 연 트랜잭션 안에서, 잠그고 읽은(GoalRepository.lock) Goal로 부른다.
// 사람이 멈춘 것(GoalStopper)은 알리지 않는다. 멈춘 사람이 이미 안다.
@Component
@ConditionalOnAppMode
class GoalFinisher(
    private val goalRepository: GoalRepository,
    private val goalDesk: GoalDesk,
    private val goalSpending: GoalSpending,
    private val goalIssueWriter: GoalIssueWriter,
    private val projectRepository: ProjectRepository,
    private val replyRepository: ReplyRepository,
    private val clock: Clock,
) {
    // remark는 끝났어도 사람이 알아야 할 말이다. 이미 끝났으면 GoalEndedException이라 두 번 알리지 않는다. 댓글을 다는 것은 ReplySender가 한다.
    fun finish(goal: Goal, remark: String?): Goal {
        val pullRequests: List<GoalPullRequest> = goalRepository.findPullRequests(goal.id)
        val ended: Goal = goalDesk.end(goal, GoalStatus.DONE, listOfNotNull(remark, describeOpen(pullRequests)).joinToString(" ").ifEmpty { null })
        val number: Int = ended.issue.number ?: return ended
        // 두기로 한 PR을 사람이 시켜 고치는 중일 수 있다.
        val isRunning: Boolean = goalRepository.findActiveTasks(ended.id).isNotEmpty()
        val body: String = goalIssueWriter.finished(ended, pullRequests, goalSpending.spentUsd(ended.id), isRunning, remark, projectRepository.findMembers(ended.projectId))
        replyRepository.append(Reply.of(checkNotNull(projectRepository.find(ended.projectId)).ref, number, body, Instant.now(clock)))
        return ended
    }

    // 사람이 두기로 한 PR은 요구 사항을 채우는 데 필요하지 않았을 뿐이다. 모두 병합한 것으로 알지 않게 적는다. 끝난 Goal의 PR은 서버가 병합하지 않는다.
    private fun describeOpen(pullRequests: List<GoalPullRequest>): String? =
        pullRequests.filter { it.isOpen }.ifEmpty { null }?.joinToString(", ", prefix = "병합하지 않은 PR이 남아 있습니다: ") { "#${it.number}" }
}

// Goal의 작업이 연 PR 하나.
class GoalPullRequest(
    val number: Int,
    private val state: PullRequestState,
    // 서버가 스스로 병합하는 PR이면 어디까지 왔는지.
    private val merge: AutoMergeStatus?,
) {
    val isMergedByServer: Boolean get() = merge == AutoMergeStatus.MERGED

    // 서버가 병합하고 아직 다시 읽지 않은 것은 OPEN으로 남아 있다(AutoMerger).
    val isMerged: Boolean get() = isMergedByServer || state == PullRequestState.MERGED

    // 병합을 시켰고 결과를 아직 모른다.
    val isMerging: Boolean get() = state == PullRequestState.OPEN && merge == AutoMergeStatus.MERGING

    val isOpen: Boolean get() = state == PullRequestState.OPEN && !isMerged && !isMerging

    val isClosed: Boolean get() = state == PullRequestState.CLOSED
}
