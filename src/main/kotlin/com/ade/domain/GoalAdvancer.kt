package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 끝나지 않은 Goal을 한 걸음씩 옮긴다. 무엇을 할지는 GoalStepChooser가 고르고, 여기서는 한다.
// 걸음마다 Goal을 잠그고 아직 해도 되는지 다시 본 뒤에 저장한다. 같은 걸음을 두 번 해도 결과가 같다. 한 번에 한 thread만 부른다(GoalScheduler).
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalAdvancer(
    private val goalRepository: GoalRepository,
    private val projectRepository: ProjectRepository,
    private val taskRepository: TaskRepository,
    private val projectCatalog: ProjectCatalog,
    private val goalStepChooser: GoalStepChooser,
    private val goalProgressReader: GoalProgressReader,
    private val goalDesk: GoalDesk,
    private val goalFinisher: GoalFinisher,
    private val goalQuestions: GoalQuestions,
    private val goalPublisher: GoalPublisher,
    private val goalSpending: GoalSpending,
    private val goalStopper: GoalStopper,
    private val goalWithdrawer: GoalWithdrawer,
    private val taskSubmitter: TaskSubmitter,
    private val taskRetrier: TaskRetrier,
    // 답을 받아 늘릴 때 더하는 값.
    private val defaultLimits: GoalLimits,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 기다릴 것이 나올 때까지 저마다 이어서 한다.
    fun advanceAll() = goalRepository.findUnended().forEach { goal ->
        try {
            var steps = 0
            while (steps < MAX_STEPS && advance(goal.id)) steps++
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            if (e is GitHubUnavailableException) log.warn("GitHub에 닿지 않아 Goal을 옮기지 못했다. 나중에 다시 한다: goal={}, {}", goal.id.value, e.toString())
            else log.error("Goal을 옮기지 못했다. 나중에 다시 한다: goal={}", goal.id.value, e)
        }
    }

    // 한 걸음 옮긴다. 기다려야 하거나 하지 못했으면 false다.
    fun advance(id: GoalId): Boolean {
        val goal: Goal = goalRepository.find(id) ?: return false
        // 멈췄거나 막힌 프로젝트의 것은 다시 시작할 때까지 그대로 둔다.
        if (goal.status.isEnded || projectRepository.findStanding(goal.projectId)?.isReady != true) return false
        // 답을 보기 전에 다른 것을 새로 물었거나(GoalPlanRecorder), 물을 까닭이 없어져 이어 갔어도 멈추라는 답은 따른다.
        goalQuestions.findAll(goal.id).find { GoalObstacle.isStop(it) }?.let { stop ->
            goalStopper.stop(goal.id, note = NOT_FOLLOWED.takeIf { stop.hasAddition })
            return true
        }
        val project: Project = checkNotNull(projectRepository.find(goal.projectId))
        val repository: TargetRepository = projectCatalog.getReady(project.ref)
        return if (goal.status == GoalStatus.ACTIVE) perform(goal, repository, goalStepChooser.choose(goal, project, repository)) else reconsider(goal, project, repository)
    }

    // 물어 둔 Goal. 답이 왔으면 따르고, 답하기 전에 물을 까닭이 없어졌으면 묻기를 그만둔다.
    private fun reconsider(goal: Goal, project: Project, repository: TargetRepository): Boolean {
        val asked: GoalAnswer? = goalQuestions.findAll(goal.id).lastOrNull()
        val answer: String? = asked?.takeIf { !it.isOpen }?.answer
        if (answer != null && asked.chosen == GoalObstacle.FINISH && goal.note == GoalObstacle.BASE_CI.question && goal.revisingSince == null) {
            return change(goal) { goalFinisher.finish(it, listOfNotNull("기준 브랜치의 CI가 통과했는지 확인하지 못했지만, 담당자가 완료로 처리했습니다.", NOT_FOLLOWED.takeIf { asked.hasAddition }).joinToString(" ")) }
        }
        // 기록이 옛것이라 물을 까닭이 없어졌는지 기록으로 알 수 없다. 답을 받을 때까지 기다린다.
        if (goal.note == GoalObstacle.RESTORED.question) return answer != null && change(goal) { carryOn(it, GoalObstacle.RESTORED, repository) }
        // 답한 뒤에 지시도 바꿨다. 지시 때문에 할 걸음이 달라져, 물은 까닭이 그대로인지 견줄 수 없다. 답부터 따른다.
        if (goal.revisingSince != null && answer != null) return change(goal) { carryOn(it, GoalObstacle.entries.find { obstacle -> obstacle.question == goal.note } ?: GoalObstacle.QUESTION, repository) }
        val step: GoalStep = goalStepChooser.choose(goal, project, repository)
        // 끝난 것을 적기만 한다. 여기서 질문을 거두면 남은 것 때문에 같은 것을 다시 묻고, 방금 온 답은 버리게 된다.
        if (step is GoalStep.Settle || step is GoalStep.Withdraw) return perform(goal, repository, step)
        val obstacle: GoalObstacle? = findStanding(goal, step)
        return when {
            obstacle != null && asked?.isOpen == true -> {
                // 묻는 것은 같고 까닭이나 권하는 것만 달라졌을 수 있다(예: 그사이 자동 병합이 멈췄다). 새로 물으면 앞의 번호로 온 답을 버리게 되어 글만 고친다.
                (step as? GoalStep.Ask)?.ask?.let { goalQuestions.refresh(goal.id, it) }
                false
            }
            obstacle != null && answer != null -> change(goal) { carryOn(it, obstacle, repository) }
            else -> change(goal) { goalDesk.resume(it) }
        }
    }

    // 물은 까닭이 아직 그대로면 그것. 없어졌으면 null이다.
    // 병합할 수 있는지 GitHub가 다시 계산하거나 CI를 다시 돌리는 동안에는 까닭이 잠시 사라진다. 그때마다 거두고 다시 물으면 댓글이 되풀이해 달린다. 하는 작업이 있으면 거둔다. 끝나면 물을 것이 달라진다.
    private fun findStanding(goal: Goal, step: GoalStep): GoalObstacle? = when (step) {
        is GoalStep.Ask -> step.obstacle.takeIf { it == GoalObstacle.QUESTION || it.question == goal.note }
        GoalStep.Wait -> BLINKING.find { it.question == goal.note }?.takeIf { goal.status == GoalStatus.LIMITED || isIdle(goal) }
        else -> null
    }

    // 앞의 것을 기다리기만 하는 작업은 하는 것이 아니다.
    private fun isIdle(goal: Goal): Boolean = goalRepository.findActiveTasks(goal.id).all { taskRepository.isBlocked(it) }

    // 계속하라는 답을 받았다. 다음에 고를 때 같은 것을 다시 묻지 않게 막던 것을 치운다.
    private fun carryOn(goal: Goal, obstacle: GoalObstacle, repository: TargetRepository) {
        val more: Goal = when (obstacle) {
            GoalObstacle.ROUND_LIMIT -> goal.withMoreRounds()
            GoalObstacle.ISSUE_LIMIT -> goal.withMoreIssues()
            GoalObstacle.BUDGET -> goal.copy(limits = goal.limits.copy(budgetUsd = maxOf(goal.limits.budgetUsd, goalSpending.spentUsd(goal.id)) + defaultLimits.budgetUsd))
            GoalObstacle.AGENT -> goal
            GoalObstacle.PUBLICATION -> goal.copy(issue = goal.issue.copy(refusals = 0)).also {
                goalRepository.findIssues(goal.id).filter { issue -> issue.issue.isRefused }.forEach { issue -> goalRepository.updateIssue(issue.copy(issue = issue.issue.copy(refusals = 0))) }
            }
            GoalObstacle.BASE_BRANCH -> goal.copy(baseBranch = repository.baseBranch).also { closeRound(goal, dropsAll = true) }
            // 다시 나누라는 답이다. 나눌 횟수가 남지 않았다고 곧바로 또 묻지 않는다.
            GoalObstacle.QUESTION, GoalObstacle.PLAN_STOPPED, GoalObstacle.PERSON, GoalObstacle.STUCK, GoalObstacle.BASE_CI, GoalObstacle.RESTORED -> {
                closeRound(goal, dropsAll = obstacle == GoalObstacle.RESTORED)
                val enough: Goal = when {
                    // 나눈 것을 만들 이슈가 모자라 물었다(GoalPlanRecorder).
                    obstacle == GoalObstacle.QUESTION && goal.status == GoalStatus.LIMITED -> goal.withMoreIssues()
                    // 백업한 뒤에 Goal의 이슈를 만들었을 수 있다. 만들어졌는지 모르는 것으로 두어, 찾아 본 뒤에만 만들게 한다(GoalPublisher).
                    obstacle == GoalObstacle.RESTORED && goal.issue.number == null -> goal.copy(issue = goal.issue.copy(requestedAt = goal.createdAt))
                    else -> goal
                }
                if (goal.round >= goal.limits.rounds) enough.withMoreRounds() else enough
            }
        }
        goalDesk.resume(more)
    }

    private fun Goal.withMoreIssues(): Goal = copy(limits = limits.copy(issues = limits.issues + defaultLimits.issues))

    private fun Goal.withMoreRounds(): Goal = copy(limits = limits.copy(rounds = limits.rounds + defaultLimits.rounds))

    private fun perform(goal: Goal, repository: TargetRepository, step: GoalStep): Boolean = when (step) {
        GoalStep.Wait -> false
        GoalStep.PublishGoal -> settle(goal, goalPublisher.publish(goal))
        is GoalStep.PublishIssue -> settle(goal, goalPublisher.publish(goal, step.issue))
        is GoalStep.StartRound -> startRound(goal, repository, step.planner)
        is GoalStep.CancelLeftovers -> {
            step.tasks.forEach { goalStopper.cancel(it) }
            true
        }
        is GoalStep.Retry -> retry(goal, step)
        is GoalStep.Adopt -> adopt(goal, step)
        is GoalStep.Submit -> submit(goal, repository, step)
        is GoalStep.Settle -> change(goal) { step.done.forEach { issue -> goalRepository.updateIssue(issue.copy(status = GoalIssueStatus.DONE)) } }
        is GoalStep.Withdraw -> withdraw(goal, repository, step.issues)
        GoalStep.CloseRound -> change(goal) { closeRound(it) }
        // 이미 물었으면 GoalPlanRecorder가 상태도 바꿨다. 백업에서 되살린 것처럼 어긋나 있으면 답을 받을 길이 없으므로 다시 나눈다.
        is GoalStep.Ask -> change(goal) { if (step.ask == null) closeRound(it) else goalDesk.ask(it, step.ask, step.obstacle.isLimit) }
        is GoalStep.Finish -> change(goal) {
            log.info("Goal을 끝냈다: goal={}, round={}", it.id.value, it.round)
            goalFinisher.finish(it, UNCHECKED.takeUnless { step.isChecked })
        }
    }

    // 하나라도 남으면 멈춰 둔 채로 다음에 다시 한다. 풀면 그 PR을 병합할 수 있다.
    private fun withdraw(goal: Goal, repository: TargetRepository, issues: List<GoalIssueProgress>): Boolean {
        val last: GoalRound = goalRepository.findRounds(goal.id).last()
        // 나누는 agent가 보기 전에 병합한 것은 이미 보고 정했다.
        val since: Instant = last.createdAt
        val results: List<Withdrawal> = issues.map { goalWithdrawer.withdraw(goal, repository.ref, it.issue, since) }
        if (Withdrawal.PENDING in results) return false
        return change(goal) {
            val now: Instant = Instant.now(clock)
            // 그만두기 전에 사람이 병합했으면 한 일이다. 하지 않은 것으로 두면 GitHub의 이슈를 닫을 때까지 되풀이해 그만두려 한다.
            issues.zip(results).filter { (_, result) -> result == Withdrawal.MERGED }.forEach { (issue, _) -> goalRepository.updateIssue(issue.issue.copy(status = GoalIssueStatus.DONE, reason = null)) }
            // 끝났다고 본 코드에는 없던 것이라 다시 보게 한다. 서버가 버린 바퀴라 사람이 정한 횟수에서 빼지 않는다.
            val isOutdated: Boolean = Withdrawal.MERGED in results && last.outcome == GoalOutcome.DONE
            if (isOutdated) closeRound(it)
            goalRepository.update((if (isOutdated) it.withOneMoreRound(now) else it).copy(revisingSince = null, updatedAt = now))
        }
    }

    // 이슈의 번호를 적기 전에 사람이 맡긴 작업에는 Goal이 없다. 상한과 멈춤을 따르게 Goal의 것으로 한다. 작업을 먼저 잠근다.
    private fun adopt(goal: Goal, step: GoalStep.Adopt): Boolean = checkNotNull(
        transactionTemplate.execute {
            taskRepository.lock(step.task)
            change(goal) {
                taskRepository.joinGoal(step.task, goal.id)
                goalRepository.updateIssue(step.issue.copy(taskId = step.task))
            }
        },
    )

    private fun settle(goal: Goal, publication: Publication): Boolean = when (publication) {
        is Publication.Published -> true
        Publication.Pending -> false
        is Publication.Refused -> change(goal) { goalDesk.ask(it, checkNotNull(GoalObstacle.PUBLICATION.ask("GitHub의 답: ${publication.reason}\nApp의 권한(Issues 쓰기)과, 저장소가 이슈를 쓰는지 확인합니다.").ask)) }
    }

    // 작업의 저장과 바퀴의 저장이 한 트랜잭션이라, 바퀴 없이 작업만 남거나 그 반대가 되지 않는다.
    private fun startRound(goal: Goal, repository: TargetRepository, planner: String): Boolean = submitting(goal) {
        val order = TaskOrder(repository, checkNotNull(goal.issue.number), PLAN_SCOPE, goal.instruction, planner, after = emptyList(), TaskKind.PLAN, goal.id)
        taskSubmitter.submit(order, after = { task ->
            val current: Goal = lockActive(goal)
            // 앞 바퀴의 나누는 작업을 사람이 다시 시켰다. 끝난 뒤에 시작한다.
            if (goalRepository.findRound(task.id) != null) throw GoalNotRunnableException()
            val now: Instant = Instant.now(clock)
            goalRepository.appendRound(GoalRound(goal.id, current.round + 1, task.id, outcome = null, summary = null, findings = emptyList(), baseCommit = null, createdAt = now, plannedAt = null, closedAt = null))
            // 바뀐 지시를 보려고 하는 바퀴다. 사람이 바꿀 때마다 할 수 있는 횟수가 줄지 않게 한다.
            val limits: GoalLimits = if (current.round > 0 && goalRepository.findInstructions(goal.id).any { it.isPending }) current.limits.copy(rounds = current.limits.rounds + 1) else current.limits
            goalRepository.update(current.copy(round = current.round + 1, limits = limits, updatedAt = now))
        })
    }

    private fun submit(goal: Goal, repository: TargetRepository, step: GoalStep.Submit): Boolean = submitting(goal) {
        val order = TaskOrder(repository, checkNotNull(step.issue.issue.number), scope = null, instruction = null, step.agent, step.after, TaskKind.CHANGE, goal.id)
        taskSubmitter.submit(order, after = {
            lockActive(goal)
            goalRepository.updateIssue(step.issue.copy(taskId = it.id))
        })
    }

    // 그사이 사람이 같은 이슈를 맡겼으면 다음에 그 작업을 삼는다(GoalStep.Adopt).
    private fun submitting(goal: Goal, submit: () -> Submission): Boolean = try {
        submit()
        true
    } catch (e: RuntimeException) {
        when (e) {
            is GoalNotRunnableException, is RepositoryNotAllowedException, is ActiveTaskExistsException, is DifferentInstructionException, is DifferentAgentException, is DifferentPriorTaskException -> {
                log.info("Goal의 작업을 아직 맡기지 못했다: goal={}, {}", goal.id.value, e.toString())
                false
            }
            else -> throw e
        }
    }

    // 고른 뒤에 멈췄거나 바뀌었으면 맡기지 않는다. 작업을 넣거나 잠근 뒤에 부른다. 먼저 부르면 그 작업을 꺼내는 worker나 같은 이슈를 맡기는 사람과 서로를 기다린다.
    private fun lockActive(goal: Goal): Goal =
        goalRepository.lock(goal.id)?.takeIf { it.status == GoalStatus.ACTIVE && it.round == goal.round && it.revisingSince == goal.revisingSince } ?: throw GoalNotRunnableException()

    // 횟수를 먼저 적는다. 적고 나서 서버가 멈추면 다시 하지 않은 채 실패로 남지만, 끝없이 다시 하지는 않는다.
    private fun retry(goal: Goal, step: GoalStep.Retry): Boolean {
        val counted: Boolean = change(goal) {
            if (step.issue != null) goalRepository.updateIssue(step.issue.copy(retries = step.issue.retries + 1))
            else goalRepository.findRounds(goal.id).last().let { goalRepository.updateRound(it.copy(retries = it.retries + 1)) }
        }
        if (!counted) return false
        try {
            taskRetrier.retry(step.task)
        } catch (e: TaskNotRetryableException) {
            log.info("그사이 사람이 다시 시켰다: task={}", step.task.value)
        } catch (e: AnotherTaskActiveException) {
            log.info("같은 이슈에 새 작업이 있다: task={}", step.task.value)
        }
        return true
    }

    // 하지 못한 이슈는 까닭과 함께 남겨 다음 바퀴의 나누는 agent에게 알린다. 지시가 바뀌어 닫는 것이면 아직 할 수 있는 이슈는 OPEN으로 두고, 이어 갈지 그 agent가 정하게 한다.
    // 앞에서 이어 온 이슈는 이 바퀴의 답을 받을 때까지 앞 바퀴의 것이라 그대로 둔다. dropsAll이면 그것까지 모두 그만둔다.
    private fun closeRound(goal: Goal, dropsAll: Boolean = false) {
        val now: Instant = Instant.now(clock)
        val round: GoalRound = goalRepository.findRounds(goal.id).lastOrNull()?.takeIf { it.closedAt == null || dropsAll } ?: return
        val carries: Boolean = goal.revisingSince != null && !dropsAll
        goalProgressReader.read(goal).filter { (it.issue.round == round.number || dropsAll) && it.issue.status == GoalIssueStatus.OPEN && !(carries && it.state.isLive) }.forEach {
            val done: Boolean = it.state == GoalIssueState.DONE
            goalRepository.updateIssue(it.issue.copy(round = round.number, status = if (done) GoalIssueStatus.DONE else GoalIssueStatus.DROPPED, reason = if (done) null else reasonOf(it)))
        }
        if (round.closedAt == null) goalRepository.updateRound(round.copy(closedAt = now))
    }

    private fun reasonOf(progress: GoalIssueProgress): String {
        val open: String? = progress.pullRequest?.takeIf { it.state == PullRequestState.OPEN }?.let { "PR이 아직 열려 있어 직접 병합할 수 있습니다(#${it.number}). 같은 작업을 다시 만들지 않습니다." }
        return listOfNotNull(progress.reason ?: "완료되기 전에 이 회차가 종료됐습니다.", open).joinToString(" ")
    }

    // Goal을 잠그고, 고를 때와 상태나 바퀴나 지시가 달라지지 않았을 때만 한다.
    private fun change(goal: Goal, write: (Goal) -> Unit): Boolean = checkNotNull(
        transactionTemplate.execute {
            val current: Goal? = goalRepository.lock(goal.id)
            if (current == null || current.status != goal.status || current.round != goal.round || current.revisingSince != goal.revisingSince) return@execute false
            write(current)
            true
        },
    )

    companion object {
        // PR의 CI는 병합하기 전에 저마다 통과했다. 모두 합친 뒤에는 아무도 확인하지 않은 것이다.
        private const val UNCHECKED = "기준 브랜치에서 실행되는 CI가 없어, 모두 병합한 뒤의 코드는 에이전트가 읽어서만 확인했습니다."

        // 멈추거나 끝내면 덧붙인 말을 읽을 agent가 없다. 한 것으로 알지 않게 Goal에 남긴다.
        private const val NOT_FOLLOWED = "답변에 추가로 적은 내용은 반영하지 않았습니다. 더 진행할 작업이 있으면 새 지시로 맡겨 주세요."

        // 나눈 이슈 여럿을 한 번에 만들고 맡길 만큼이다. 잘못 골라 되풀이해도 멈춘다.
        private const val MAX_STEPS = 50

        // 잠시 사라졌다가 다시 생길 수 있는 까닭.
        private val BLINKING: Set<GoalObstacle> = setOf(GoalObstacle.PERSON, GoalObstacle.BASE_CI, GoalObstacle.BUDGET)
        const val PLAN_SCOPE = "goal-plan"
    }
}
