package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.GoalRepository
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 나누는 작업(TaskKind.PLAN)이 끝나면 agent의 답을 읽어 바퀴와 이슈로 저장하고 작업을 끝낸다. GitHub에 이슈를 만들거나 Goal을 끝내는 것은 저장한 것을 보고 다른 곳이 한다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class GoalPlanRecorder(
    private val goalRepository: GoalRepository,
    private val goalQuestions: GoalQuestions,
    private val goalDesk: GoalDesk,
    private val goalProgressReader: GoalProgressReader,
    private val goalPlanReader: GoalPlanReader,
    private val taskReader: TaskReader,
    private val taskMover: TaskMover,
    private val attemptRejecter: AttemptRejecter,
    private val workspaceManager: WorkspaceManager,
    private val workspaceCleaner: WorkspaceCleaner,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 기본값(REPEATABLE READ)이면 Goal을 잠그기를 기다린 사이에 바뀐 바퀴를 보지 못한다.
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // 저장하기 전에 서버가 멈췄으면 agent를 다시 실행하지 않고 이것부터 다시 한다(TaskClaimer). agent가 파일을 바꿨어도 검증하거나 push하지 않고 버린다.
    // 답을 읽을 수 없으면 FAILED다. 그 답은 다시 쓰지 않으므로 다시 맡기면 agent를 새로 실행한다.
    fun record(task: Task): Task {
        val moved: Task = try {
            save(task, read(task))
        } catch (e: MalformedGoalPlanException) {
            log.warn("나눈 답을 읽지 못했다: task={}, {}", task.id.value, e.reason)
            attemptRejecter.reject(task, TaskFailure(FailureCause.PLAN_UNREADABLE, "목표를 나눈 답을 읽지 못했습니다. ${e.reason}"))
            taskReader.read(task.id)
        }
        workspaceCleaner.clean(moved)
        return moved
    }

    private class ReadPlan(val plan: GoalPlan, val baseCommit: String, val startedAt: Instant)

    // 근거를 git으로 찾으므로 트랜잭션 밖에서 읽는다. 기다리는 답이 아니면 읽지 않고 null이다.
    private fun read(task: Task): ReadPlan? {
        val goal: Goal = goalRepository.find(goalId(task)) ?: return null
        if (findAwaited(goal, task) == null) return null
        val attempt: AttemptRecord = taskReader.readHistory(task.id).attempts.last()
        val terms: GoalPlanTerms = GoalPlanTerms.of(goal, goalRepository.findRounds(goal.id), goalProgressReader.read(goal), goalQuestions.findAll(goal.id), goalRepository.findInstructions(goal.id), attempt.startedAt)
        val baseCommit: String = workspaceManager.startCommit(task)
        return ReadPlan(goalPlanReader.read(attempt.finalResponse, terms, RepositorySnapshot(task.repository, baseCommit)), baseCommit, attempt.startedAt)
    }

    // 잠그는 차례는 작업, Goal이다. 작업은 상태를 옮기면서 잠긴다.
    private fun save(task: Task, read: ReadPlan?): Task = checkNotNull(
        transactionTemplate.execute {
            val moved: Task = taskMover.move(task, TaskStatus.NO_CHANGES)
            // 취소를 받았으면 답도 쓰지 않는다.
            if (read != null && moved.status == TaskStatus.NO_CHANGES) {
                val goal: Goal? = goalRepository.lock(goalId(task))
                // 읽는 사이에 멈췄을 수 있다.
                val round: GoalRound? = goal?.let { findAwaited(it, task) }
                if (goal != null && round != null) store(goal, round, read)
            }
            moved
        },
    )

    // 이 작업의 답을 기다리는 바퀴. Goal이 끝났거나, 다른 작업이 맡았거나, 이미 저장했거나 닫았으면 null이다.
    private fun findAwaited(goal: Goal, task: Task): GoalRound? =
        goalRepository.findRound(task.id)?.takeIf { !goal.status.isEnded && it.goalId == goal.id && it.number == goal.round && it.awaitsPlan }

    private fun store(goal: Goal, round: GoalRound, read: ReadPlan) {
        val now: Instant = Instant.now(clock)
        // agent가 시작한 뒤에 사람이 지시를 바꿨다. 앞의 지시만 보고 낸 답은 쓰지 않는다. 바뀐 지시는 다음 바퀴가 본다.
        if (goalRepository.findInstructions(goal.id).any { it.isPending && it.createdAt.isAfter(read.startedAt) }) {
            log.info("그사이 지시가 바뀌어 나눈 답을 쓰지 않는다: goal={}, 바퀴={}", goal.id.value, round.number)
            return goalRepository.updateRound(round.copy(closedAt = now))
        }
        val plan: GoalPlan = read.plan
        val progress: List<GoalIssueProgress> = goalProgressReader.read(goal)
        // 끝났다고 본 코드에 없던 것이 그 뒤에 병합됐다. 그만두기로 한 것일 수도 있다. 병합한 코드를 다시 보게 한다.
        if (plan is GoalPlan.Done && progress.any { it.pullRequest?.state == PullRequestState.MERGED && it.pullRequest.endedAt?.isAfter(read.startedAt) == true }) {
            log.info("그사이 병합한 것이 있어 끝났다는 답을 쓰지 않는다: goal={}, 바퀴={}", goal.id.value, round.number)
            // 서버가 버린 것이라 사람이 정한 횟수에서 빼지 않는다. 바뀐 지시가 있으면 다음 바퀴를 시작할 때 는다(GoalAdvancer).
            if (goalRepository.findInstructions(goal.id).none { it.isPending }) goalRepository.update(goal.withOneMoreRound(now))
            return goalRepository.updateRound(round.copy(closedAt = now))
        }
        val issues: List<GoalIssue> = progress.map { it.issue }
        val ask: GoalAsk? = when (plan) {
            is GoalPlan.Ask -> with(plan.question) { GoalAsk(text, plan.summary, options, recommended, reason) }
            is GoalPlan.Issues -> if (plan.issues.isNotEmpty() && issues.size + plan.issues.size > goal.limits.issues) askForMore(goal, plan) else null
            is GoalPlan.Done -> null
        }
        val outcome: GoalOutcome = when {
            ask != null -> GoalOutcome.QUESTION
            plan is GoalPlan.Issues -> GoalOutcome.ISSUES
            else -> GoalOutcome.DONE
        }
        goalRepository.updateRound(round.copy(outcome = outcome, summary = plan.summary, findings = plan.findings, baseCommit = read.baseCommit, plannedAt = now))
        goalRepository.markInstructionsSeen(goal.id, round.number)
        settleCarried(progress.filter { it.issue.status == GoalIssueStatus.OPEN && it.issue.round < round.number }, plan.stops, round, outcome)
        // 앞의 바퀴에서 그만두기로 했지만 아직 PR을 닫지 못한 것도 든다. GoalStepChooser와 같은 것을 본다.
        val isWithdrawing: Boolean = goalRepository.findIssues(goal.id).any { it.isWithdrawing }
        val updated: Goal = goal.copy(
            requirements = plan.requirements.ifEmpty { goal.requirements },
            // 하지 않기로 한 PR을 닫을 때까지는 병합하지 않는다. 다 닫으면 GoalAdvancer가 푼다.
            revisingSince = if (isWithdrawing) goal.revisingSince ?: now.truncatedTo(ChronoUnit.MICROS) else null,
            updatedAt = now,
        ).also { goalRepository.update(it) }
        when {
            // 이미 상한에 닿아 멈춘 Goal을 다시 실행할 수 있는 상태로 바꾸지 않는다.
            ask != null -> goalDesk.ask(updated, ask, limited = plan is GoalPlan.Issues || goal.status == GoalStatus.LIMITED)
            plan is GoalPlan.Issues -> append(updated, round, plan.issues, last = issues.maxOfOrNull { it.number } ?: 0, now)
        }
        log.info("Goal을 나눈 답을 저장했다: goal={}, 바퀴={}, 결과={}", goal.id.value, round.number, outcome)
    }

    // 앞의 바퀴에서 이어 온 이슈를 답에 따라 옮긴다. 물었으면 답을 받을 때까지 그대로 이어 가고, 그 뒤의 바퀴가 다시 정한다.
    private fun settleCarried(carried: List<GoalIssueProgress>, stops: List<PlannedStop>, round: GoalRound, outcome: GoalOutcome) {
        val stopped: Map<Int, PlannedStop> = stops.associateBy { it.issue }
        val (withdrawn: List<GoalIssueProgress>, kept: List<GoalIssueProgress>) = carried.partition { it.issue.number in stopped && it.state != GoalIssueState.DONE }
        withdrawn.forEach { goalRepository.updateIssue(it.issue.copy(status = GoalIssueStatus.WITHDRAWN, reason = stopped.getValue(it.issue.number).reason)) }
        when (outcome) {
            GoalOutcome.ISSUES -> kept.forEach { goalRepository.updateIssue(it.issue.copy(round = round.number)) }
            // 할 수 있는 것은 모두 그만두기로 했다(GoalPlanReader). 이미 끝났거나 하지 못한 것만 남았다.
            GoalOutcome.DONE -> kept.forEach { goalRepository.updateIssue(it.issue.copy(status = if (it.state == GoalIssueState.DONE) GoalIssueStatus.DONE else GoalIssueStatus.DROPPED, reason = it.reason)) }
            GoalOutcome.QUESTION -> {}
        }
    }

    // 번호는 앞의 바퀴에서 이어 센다. 답에 적은 순서(after)도 그만큼 옮긴다.
    private fun append(goal: Goal, round: GoalRound, planned: List<PlannedIssue>, last: Int, now: Instant) = planned.forEachIndexed { index, issue ->
        goalRepository.appendIssue(
            GoalIssue(
                id = "gis_" + UUID.randomUUID().toString().replace("-", ""),
                goalId = goal.id,
                number = last + index + 1,
                round = round.number,
                title = issue.title,
                body = issue.body,
                after = issue.after?.let { last + it },
                issue = IssuePublication.NONE,
                taskId = null,
                retries = 0,
                status = GoalIssueStatus.OPEN,
                reason = null,
                createdAt = now,
            ),
        )
    }

    // 상한을 늘리면 그때의 코드를 보고 다시 나눈다. 만들지 못한 이슈는 저장하지 않고 제목만 보여 준다.
    private fun askForMore(goal: Goal, plan: GoalPlan.Issues) = GoalAsk(
        question = "이슈를 ${goal.limits.issues}개까지 만들었는데 할 일이 남았습니다. 더 할까요?",
        background = "${plan.summary}\n\n더 만들려던 이슈:\n${plan.issues.joinToString("\n") { "- ${it.title}" }}",
        options = listOf(GoalObstacle.MORE_ISSUES, GoalObstacle.STOP),
        recommended = 1,
        reason = "남은 일이 무엇인지 알고 있어 이어서 할 수 있습니다.",
    )

    private fun goalId(task: Task): GoalId = checkNotNull(task.goalId) { "Goal이 없는 작업입니다: ${task.id.value}" }
}
