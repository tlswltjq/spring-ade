package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.AutoMergeRepository
import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// Goal이 지금 할 한 걸음을 DB에 있는 것만 보고 고른다. 앞에서 어디까지 했는지 기억하지 않으므로, 서버가 언제 멈췄다 켜져도 같은 것을 고른다.
// 차례: Goal의 이슈 만들기 -> 나누기 -> 나눈 이슈를 만들고 맡기기 -> 모두 멈추기를 기다리기 -> 바퀴 끝내기 -> 다시 나누기. 나누는 agent가 끝났다고 보면 CI를 확인하고 끝낸다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalStepChooser(
    private val goalRepository: GoalRepository,
    private val autoMergeRepository: AutoMergeRepository,
    private val taskRepository: TaskRepository,
    private val taskReader: TaskReader,
    private val goalProgressReader: GoalProgressReader,
    private val goalPlannerRegistrar: GoalPlannerRegistrar,
    private val goalSpending: GoalSpending,
    private val agentReader: AgentReader,
    private val ciRuns: CiRuns,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun choose(goal: Goal, project: Project, repository: TargetRepository): GoalStep {
        if (repository.baseBranch != goal.baseBranch) {
            return GoalObstacle.BASE_BRANCH.ask("시작할 때는 `${goal.baseBranch}`였고 지금은 `${repository.baseBranch}`입니다. 이미 연 PR은 앞의 branch로 열려 있습니다.")
        }
        if (goal.issue.number == null) return if (goal.issue.isRefused) refused() else GoalStep.PublishGoal
        val rounds: List<GoalRound> = goalRepository.findRounds(goal.id)
        val round: GoalRound? = rounds.lastOrNull()
        if (goal.revisingSince != null) return revise(goal, project, repository, rounds)
        return when {
            round == null || round.closedAt != null -> startRound(goal, project, round)
            round.outcome == null -> waitForPlan(goal, project, repository, rounds)
            round.outcome == GoalOutcome.QUESTION -> GoalStep.Ask(GoalObstacle.QUESTION, ask = null)
            round.outcome == GoalOutcome.DONE -> confirmDone(goal, repository, round)
            else -> workOn(goal, repository, rounds)
        }
    }

    // 지시가 바뀌었다. 바뀐 지시를 본 agent의 답이 올 때까지 다른 일은 하지 않는다. 실행 중인 다른 작업은 그대로 둔다.
    private fun revise(goal: Goal, project: Project, repository: TargetRepository, rounds: List<GoalRound>): GoalStep {
        val pending: List<GoalInstruction> = goalRepository.findInstructions(goal.id).filter { it.isPending }
        val round: GoalRound? = rounds.lastOrNull()
        return when {
            // 답까지 받아 저장했다(GoalPlanRecorder). 이슈를 닫았으면 이미 그만둔 것이다. 그 뒤에 사람이 다시 연 PR은 닫지 않는다.
            pending.isEmpty() -> GoalStep.Withdraw(goalProgressReader.read(goal).filter { it.issue.isWithdrawing })
            round == null || round.closedAt != null -> startRound(goal, project, round)
            round.outcome == null && canSee(round, pending) -> waitForPlan(goal, project, repository, rounds)
            else -> GoalStep.CloseRound
        }
    }

    // 지시를 모두 더한 뒤에 시작한 바퀴거나, 나누는 agent가 아직 시작하지 않았거나, 더한 뒤에 시작했다. 먼저 시작했으면 답을 기다리지 않는다. 닫으면 다음 바퀴를 시작하며 취소한다.
    private fun canSee(round: GoalRound, pending: List<GoalInstruction>): Boolean {
        if (pending.none { it.createdAt.isAfter(round.createdAt) }) return true
        val history: TaskHistory = taskReader.readHistory(round.taskId)
        return history.task.status == TaskStatus.QUEUED || history.attempts.lastOrNull()?.let { last -> pending.none { it.createdAt.isAfter(last.startedAt) } } == true
    }

    private fun refused(): GoalStep = GoalObstacle.PUBLICATION.ask("App의 권한(Issues 쓰기)과, 저장소가 이슈를 쓰는지 확인합니다.")

    private fun startRound(goal: Goal, project: Project, last: GoalRound?): GoalStep {
        // 새 바퀴의 일과 겹치지 않게 먼저 멈춘다.
        val dropped: List<TaskId> = goalRepository.findIssues(goal.id).filter { it.round == last?.number && it.status == GoalIssueStatus.DROPPED }.mapNotNull { it.taskId }
        // 나누는 도중에 닫은 바퀴면 나누는 작업도 멈춘다.
        val leftovers: List<TaskId> = (listOfNotNull(last?.taskId) + dropped).let { taskRepository.findAll(it) }.filter { it.prUrl == null && it.cancelable }.map { it.id }
        if (leftovers.isNotEmpty()) return GoalStep.CancelLeftovers(leftovers)
        // 지시가 바뀌어 하는 바퀴는 상한에 세지 않는다(GoalAdvancer).
        if (goal.round >= goal.limits.rounds && goal.revisingSince == null) return GoalObstacle.ROUND_LIMIT.ask("${goal.limits.rounds}회차까지 했습니다. ${history(goal)}")
        return checkBudget(goal) ?: withAgent({ goalPlannerRegistrar.prepare(project) }) { GoalStep.StartRound(it) }
    }

    private fun waitForPlan(goal: Goal, project: Project, repository: TargetRepository, rounds: List<GoalRound>): GoalStep {
        val round: GoalRound = rounds.last()
        val task: Task = checkNotNull(taskRepository.find(round.taskId))
        // 바퀴를 읽고 작업을 읽는 사이에 나눈 답을 저장했으면(GoalPlanRecorder) 작업만 끝나 보인다. 나누지 못한 것으로 보고 바퀴를 닫으면 방금 나눈 것을 버린다.
        if (task.status.isEnded && goalRepository.findRound(task.id)?.outcome != null) return choose(goal, project, repository)
        return when {
            task.status == TaskStatus.QUEUED -> checkBudget(goal) ?: GoalStep.Wait
            !task.status.isEnded -> GoalStep.Wait
            task.status == TaskStatus.CANCELED -> GoalObstacle.PLAN_STOPPED.ask("${round.number}회차에서 코드를 보고 이슈로 나누던 작업입니다.")
            task.status == TaskStatus.FAILED && GoalProgressReader.isRetryable(task.failureCause) && round.retries < GoalProgressReader.MAX_RETRIES -> GoalStep.Retry(task.id, issue = null)
            else -> closeRound(rounds, goalProgressReader.read(goal))
        }
    }

    // 요구 사항을 모두 채웠다는 것은 agent의 말이다. 본 commit의 CI가 통과했을 때만 끝낸다. CI가 없는 저장소면 말을 따른다.
    private fun confirmDone(goal: Goal, repository: TargetRepository, round: GoalRound): GoalStep {
        val commit: String = round.baseCommit ?: return GoalObstacle.BASE_CI.ask("나누는 작업이 어느 커밋을 보았는지 알 수 없습니다.")
        val since: Instant = round.plannedAt ?: round.createdAt
        fun isPast(limit: Duration): Boolean = since.isBefore(Instant.now(clock).minus(limit))
        val status: CiStatus? = try {
            ciRuns.readPushStatus(repository.ref, repository.baseBranch, commit)
        } catch (e: IllegalStateException) {
            // GitHub가 보여 주지 않는다. 권한을 고칠 때까지 같은 답이라, 기다리기만 하면 아무도 모른다.
            log.warn("기준 branch의 CI를 읽지 못했다: repo={}, commit={}, {}", repository.name, commit, e.message)
            return GoalObstacle.BASE_CI.ask("커밋 ${commit.take(7)}의 CI를 읽지 못했습니다. App의 권한(Actions 읽기)을 확인합니다. 고치면 답하지 않아도 이어 갑니다.")
        }
        return when (status) {
            CiStatus.PASSED -> GoalStep.Finish(isChecked = true)
            CiStatus.RUNNING -> if (isPast(CI_LIMIT)) GoalObstacle.BASE_CI.ask("커밋 ${commit.take(7)}의 CI가 하루 넘게 끝나지 않았습니다.") else GoalStep.Wait
            CiStatus.FAILED -> GoalObstacle.BASE_CI.ask(listOfNotNull("커밋 ${commit.take(7)}의 CI가 실패했습니다.", autoMergeRepository.findPolicy(goal.projectId).haltedReason).joinToString("\n\n"))
            CiStatus.STOPPED -> GoalObstacle.BASE_CI.ask("커밋 ${commit.take(7)}의 CI가 취소됐거나 승인을 기다립니다.")
            null -> if (isPast(CI_START_LIMIT)) GoalStep.Finish(isChecked = false) else GoalStep.Wait
        }
    }

    private fun workOn(goal: Goal, repository: TargetRepository, rounds: List<GoalRound>): GoalStep {
        val all: List<GoalIssueProgress> = goalProgressReader.read(goal)
        val issues: List<GoalIssueProgress> = all.filter { it.issue.round == rounds.last().number }
        fun find(state: GoalIssueState): List<GoalIssueProgress> = issues.filter { it.state == state }

        find(GoalIssueState.DONE).filter { it.issue.status == GoalIssueStatus.OPEN }.ifEmpty { null }?.let { done -> return GoalStep.Settle(done.map { it.issue }) }
        issues.firstOrNull { it.task != null && it.issue.taskId == null }?.let { return GoalStep.Adopt(it.issue, checkNotNull(it.task).id) }
        val todo: List<GoalIssueProgress> = find(GoalIssueState.TODO)
        val retry: List<GoalIssueProgress> = find(GoalIssueState.RETRY)
        // 이미 도는 것을 기다리기만 하면 되면 상한을 보지 않는다.
        if (todo.isNotEmpty() || retry.isNotEmpty() || issues.any { it.needsMoney || (it.task?.status == TaskStatus.QUEUED && it.state == GoalIssueState.RUNNING) }) checkBudget(goal)?.let { return it }
        // 맡을 에이전트가 없는데 다시 시키면 또 실패하고, 이슈를 버린 뒤에야 묻게 된다.
        retry.firstOrNull()?.let { return withAgent({ agentReader.resolveName(repository, requested = null) }) { _ -> GoalStep.Retry(checkNotNull(it.task).id, it.issue) } }
        // 모두 만든 뒤에 맡긴다. 뒤의 이슈가 앞의 작업을 기다리게 하려면 앞의 것부터 맡겨야 한다.
        todo.firstOrNull { it.issue.issue.number == null }?.let {
            return when {
                it.issue.number > goal.limits.issues -> GoalObstacle.ISSUE_LIMIT.ask("이슈를 ${goal.limits.issues}개 만들었고, ${todo.count { left -> left.issue.issue.number == null }}개가 남았습니다. ${history(goal)}")
                it.issue.issue.isRefused -> refused()
                else -> GoalStep.PublishIssue(it.issue)
            }
        }
        todo.firstOrNull()?.let {
            val after: List<TaskId> = it.issue.after.mapNotNull { number -> all.single { prior -> prior.issue.number == number }.task?.id }
            return withAgent({ agentReader.resolveName(repository, requested = null) }) { agent -> GoalStep.Submit(it.issue, after, agent) }
        }
        if (find(GoalIssueState.RUNNING).isNotEmpty()) return GoalStep.Wait
        val left: List<GoalIssueProgress> = (find(GoalIssueState.PERSON) + find(GoalIssueState.STOPPED)).sortedBy { it.issue.number }
        if (left.isNotEmpty()) {
            // 취소하거나 닫은 것만 남았으면 자동 병합과 상관이 없다.
            val isHalted: Boolean = find(GoalIssueState.PERSON).isNotEmpty() && autoMergeRepository.findPolicy(goal.projectId).haltedReason != null
            val background: String = left.joinToString("\n") { "- ${it.label}: ${it.reason ?: "앞의 이슈를 기다립니다."}" }
            // 깨진 것 위에서 새 회차를 시작하라고 권하지 않는다.
            return if (isHalted) GoalObstacle.PERSON.ask(background, recommended = null, reason = GoalObstacle.HALTED) else GoalObstacle.PERSON.ask(background)
        }
        return closeRound(rounds, all)
    }

    // 두 바퀴를 잇달아 병합한 것 없이 끝내면, 같은 일을 되풀이하며 비용만 쓰는 것일 수 있다.
    private fun closeRound(rounds: List<GoalRound>, all: List<GoalIssueProgress>): GoalStep {
        val fruitless: Boolean = rounds.size > 1 && rounds.takeLast(2).all { round -> round.outcome != GoalOutcome.QUESTION && round.outcome != GoalOutcome.DONE && all.none { it.issue.round == round.number && it.isMerged } }
        if (!fruitless || rounds.takeLast(2).any { round -> isInterrupted(round) || all.any { it.isMergedDuring(round) } }) return GoalStep.CloseRound
        val failures: List<String> = rounds.takeLast(2).flatMap { round ->
            val plan: String? = if (round.outcome == null) taskRepository.find(round.taskId)?.failureReason else null
            listOfNotNull(plan?.let { "- 나누기: $it" }) + all.filter { it.issue.round == round.number && it.reason != null }.map { "- ${it.label}: ${it.reason}" }
        }
        return GoalObstacle.STUCK.ask(failures.ifEmpty { listOf("모든 작업에서 변경할 내용이 없다고 판단했습니다.") }.joinToString("\n"))
    }

    // 앞의 바퀴에서 나눈 것이 이 바퀴에 병합됐다. 나누는 사이에 병합되어 답을 버린 바퀴(GoalPlanRecorder)에는 이 바퀴의 이슈가 없다.
    private fun GoalIssueProgress.isMergedDuring(round: GoalRound): Boolean =
        isMerged && pullRequest?.endedAt?.let { it.isAfter(round.createdAt) && round.closedAt?.isBefore(it) != true } == true

    // 도중에 지시가 바뀌어 끊긴 바퀴. 병합한 것이 없어도 되풀이한 것이 아니다.
    private fun isInterrupted(round: GoalRound): Boolean =
        goalRepository.findInstructions(round.goalId).any { !it.createdAt.isBefore(round.createdAt) && round.closedAt?.isBefore(it.createdAt) != true }

    // 실행 중인 작업은 상한만큼 쓴 것으로 센다. 끝나면 줄 수 있어 그때까지 묻지 않는다.
    private fun checkBudget(goal: Goal): GoalStep? = when {
        !goalSpending.isExhausted(goal) -> null
        taskRepository.findAll(goalRepository.findActiveTasks(goal.id)).any { it.status == TaskStatus.RUNNING } -> GoalStep.Wait
        else -> GoalObstacle.BUDGET.ask("상한 ${goal.limits.budgetUsd.toPlainString()}달러 가운데 ${goalSpending.spentUsd(goal.id).toPlainString()}달러쯤 썼습니다(추정). ${history(goal)}")
    }

    private fun history(goal: Goal): String {
        val issues: List<GoalIssueProgress> = goalProgressReader.read(goal)
        return "이슈 ${issues.count { it.issue.issue.number != null }}개를 만들었고 ${issues.count { it.state == GoalIssueState.DONE }}개를 끝냈습니다."
    }

    // 에이전트를 쓸 수 없으면 묻는다. 고치면 다음에 볼 때 답하지 않아도 이어 간다.
    private fun withAgent(name: () -> String, step: (String) -> GoalStep): GoalStep = try {
        step(name())
    } catch (_: AgentNotRegisteredException) {
        GoalObstacle.AGENT.ask("맡을 에이전트가 등록되어 있지 않습니다. 에이전트의 화면과 프로젝트의 설정을 확인합니다.")
    } catch (_: AgentNotSuitableException) {
        GoalObstacle.AGENT.ask("설정된 에이전트는 코드를 수정하는 작업을 맡을 수 없습니다. 프로젝트 설정에서 다른 에이전트를 선택하거나, 해당 에이전트에 코드 수정 도구를 추가해 주세요.")
    } catch (e: SettingsRejectedException) {
        GoalObstacle.AGENT.ask("코드를 보고 나눌 에이전트를 만들 수 없습니다. ${e.reason}")
    } catch (e: AgentRejectedException) {
        GoalObstacle.AGENT.ask("코드를 보고 나눌 에이전트를 만들 수 없습니다(${e.rejection}). 자원의 설정을 확인합니다.")
    }

    companion object {
        // 방금 병합한 commit의 CI가 아직 시작하지 않았을 수 있다. 이만큼 지나도 없으면 기준 branch에는 CI가 없는 저장소로 본다.
        private val CI_START_LIMIT: Duration = Duration.ofMinutes(10)
        private val CI_LIMIT: Duration = Duration.ofDays(1)
    }
}
