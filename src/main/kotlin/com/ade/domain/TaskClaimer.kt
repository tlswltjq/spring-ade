package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.measureTimedValue
import kotlin.time.toJavaDuration
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 기다리는 작업을 하나 꺼내 RUNNING으로 바꾸고, 자원을 예약해 실행 시도를 만든다. 오래 기다린 것부터 보고, 먼저 끝나야 할 작업이 남았거나 지금 실행할 수 없는 작업은 건너뛴다.
// 지난번에 agent가 끝난 뒤 서버가 멈췄거나 push하지 못한 작업이면 새 시도를 만들지 않고 그 시도를 이어 간다.
@Component
@ConditionalOnWorker
class TaskClaimer(
    private val taskRepository: TaskRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val workspaceManager: WorkspaceManager,
    private val diskGuard: DiskGuard,
    private val cancelSignals: CancelSignals,
    private val agentReader: AgentReader,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val goalSpending: GoalSpending,
    private val taskBudgetPolicy: TaskBudgetPolicy,
    private val resourceReserver: ResourceReserver,
    private val runMetrics: RunMetrics,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // 기본값(REPEATABLE READ)은 읽은 행의 사이까지 잠가, 그동안 새 작업의 접수가 기다린다. 예약도 그 전에 끝난 예약을 보아야 한다.
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // 지금 실행할 수 있는 작업이 없거나 디스크가 모자라면 null이다.
    fun claim(): ClaimedTask? {
        // 이어 갈 작업도 검증이 디스크를 쓴다.
        if (diskGuard.findShortage() != null) return null
        val (claimed: ClaimedTask?, took: Duration) = measureTimedValue { findClaimable() }
        runMetrics.searched(took.toJavaDuration(), found = claimed != null)
        return claimed
    }

    private fun findClaimable(): ClaimedTask? {
        // 이어 갈 수 있는 작업은 자원이 없어도 꺼낸다.
        val resumable: Set<TaskId> = taskAttemptRepository.findResumable()
        // 자원이 없는 에이전트. 같은 에이전트의 뒤의 작업은 보지 않는다.
        // 구현은 fallback만 할 수 있어도 리뷰는 자기가 할 수 있는 에이전트가 있어, 하는 일도 함께 본다.
        val waiting: MutableSet<Pair<String?, Boolean>> = mutableSetOf()
        // 새 시도에 쓸 금액이 남지 않은 Goal. 이어 갈 수 있는 작업은 금액이 들지 않는다.
        val exhausted: MutableSet<GoalId> = mutableSetOf()
        for (task: Task in taskRepository.findReady()) {
            val duty: Pair<String?, Boolean> = (agentReader.findReviewer(task) ?: task.agentName) to agentReader.needsCodeChange(task)
            if (duty in waiting && task.id !in resumable) continue
            if (task.goalId in exhausted && task.id !in resumable && !goalGate.isAsked(task)) continue
            when (val claim: Claim = tryClaim(task.id)) {
                is Claim.Claimed -> return claim.task
                Claim.NoResource -> waiting += duty
                is Claim.GoalExhausted -> exhausted += claim.id
                Claim.Skipped -> {}
            }
        }
        return null
    }

    private sealed interface Claim {
        class Claimed(val task: ClaimedTask) : Claim

        // 자리나 예산, 맡을 에이전트가 없어 QUEUED로 남겼다.
        data object NoResource : Claim

        // 속한 Goal에 쓸 금액이 남지 않아 QUEUED로 남겼다. 실패가 아니다. 사람이 상한을 늘리면 그대로 이어 간다.
        class GoalExhausted(val id: GoalId) : Claim

        // 다른 worker가 먼저 꺼냈거나, 프로젝트나 Goal이 일을 맡지 않거나, 실행할 수 없어 끝냈다.
        data object Skipped : Claim
    }

    // 상태를 바꾸는 것과 시도를 만드는 것이 한 트랜잭션이다. 시도 없이 RUNNING인 작업은 생기지 않는다.
    private fun tryClaim(id: TaskId): Claim {
        var opened: CancelSignal? = null
        try {
            return checkNotNull(
                transactionTemplate.execute {
                    val queued: Task? = taskRepository.lockQueued(id)
                    // 신호가 열려 있으면 앞의 실행이 작업 공간을 치우는 중이다. 끝난 뒤에 꺼낸다.
                    // 목록을 읽은 뒤에 프로젝트나 Goal이 멈추거나 막혔으면 기다리게 둔다.
                    if (queued == null || cancelSignals.find(id) != null || !projectGate.lockReady(queued.repository)) return@execute Claim.Skipped
                    val goal: Goal? = when (val gate: GoalClaim = goalGate.lock(queued)) {
                        GoalClaim.Free -> null
                        GoalClaim.Stopped -> return@execute Claim.Skipped
                        is GoalClaim.Ready -> gate.goal
                    }
                    claim(queued, goal) { cancelSignals.open(id).also { opened = it } }
                },
            )
        } catch (e: Exception) {
            // 저장됐는데 응답만 받지 못했을 수 있다. 신호를 닫아 두면 버려진 작업으로 정리한다(AbandonedTaskRecoverer).
            opened?.let { cancelSignals.close(id, it) }
            throw e
        }
    }

    // goal은 이 작업이 상한을 따를 Goal이다. 없을 수 있다.
    private fun claim(queued: Task, goal: Goal?, openSignal: () -> CancelSignal): Claim {
        val last: AttemptRecord? = taskAttemptRepository.findAll(queued.id).lastOrNull()
        if (last?.isReusableFor(queued) == true && workspaceManager.exists(queued)) {
            // agent는 다시 실행하지 않으므로 에이전트를 고르거나 자원을 예약하지 않는다.
            val finished = TaskAttempt(last.id, queued.id, last.number, last.startedAt, last.fixNumber)
            val task: Task = taskMover.move(queued, TaskStatus.RUNNING)
            return Claim.Claimed(ClaimedTask(task, finished, assignment = null, openSignal()))
        }
        val budget = TaskBudget(taskBudgetPolicy.limitUsd, taskAttemptRepository.sumCosts(queued.id), goal?.let { goalSpending.remainingUsd(it) })
        if (budget.isSpent) {
            // 검증에 실패해 이어서 고치려던 것이면 무엇이 실패했는지도 남긴다.
            val reason: String = listOfNotNull("${budget.description} 더 실행하지 않고 멈췄습니다.", last?.takeIf { it.checkFailure != null }?.failureReason).joinToString(" ")
            taskMover.move(queued, TaskStatus.FAILED, TaskFailure(FailureCause.BUDGET, reason))
            return Claim.Skipped
        }
        if (goal != null && goalSpending.isExhausted(goal)) return Claim.GoalExhausted(goal.id)
        // 접수할 때 등록된 에이전트만 받으므로, 없는 것은 에이전트를 고를 수 없던 때에 접수한 작업뿐이다. 기본 에이전트를 등록할 때까지 기다린다.
        val agents: List<RegisteredAgent> = agentReader.findAllFor(queued).ifEmpty {
            if (!agentReader.isRegistered(queued)) return Claim.NoResource
            // 맡긴 뒤에 도구를 뺐거나, 도구를 보지 않던 때에 맡겼다. 기다려도 실행할 수 없고, 기다리게 두면 같은 PR의 병합까지 멈춘다.
            val reason = "맡긴 에이전트(${agentReader.nameOf(queued)})에 코드를 고칠 도구가 없어 실행할 수 없습니다. 에이전트에 Edit과 Write를 더한 뒤 다시 맡기거나, 다른 에이전트에 새로 맡겨 주세요."
            taskMover.move(queued, TaskStatus.FAILED, TaskFailure(FailureCause.RESOURCE_SETTING, reason))
            return Claim.Skipped
        }
        val assignment: AgentAssignment = try {
            reserve(agents, budget) ?: return Claim.NoResource
        } catch (e: AgentRejectedException) {
            // 에이전트를 등록한 뒤에 자원의 설정이 바뀌었다. 기다려도 실행할 수 없다. 설정이나 에이전트를 고친 뒤 다시 맡기면 된다.
            val reason = "에이전트(${agents.joinToString { it.profile.name }})가 쓰는 자원의 설정이 바뀌어 실행할 수 없습니다. 자원의 설정(ade.resources)을 확인해 주세요."
            taskMover.move(queued, TaskStatus.FAILED, TaskFailure(FailureCause.RESOURCE_SETTING, reason))
            return Claim.Skipped
        }
        val task: Task = taskMover.move(queued, TaskStatus.RUNNING)
        val attempt = TaskAttempt(
            id = AttemptId("att_" + UUID.randomUUID().toString().replace("-", "")),
            taskId = task.id,
            number = (last?.number ?: 0) + 1,
            startedAt = Instant.now(clock),
            fixNumber = task.fixNumber,
        )
        val cancel: CancelSignal = openSignal()
        taskAttemptRepository.append(attempt, assignment)
        return Claim.Claimed(ClaimedTask(task, attempt, assignment, cancel))
    }

    // 에이전트의 금액 상한을 작업과 Goal에 쓸 수 있는 만큼으로 줄여 예약한다.
    private fun reserve(agents: List<RegisteredAgent>, budget: TaskBudget): AgentAssignment? {
        val assignment: AgentAssignment = resourceReserver.reserve(agents.map { budget.limit(it) }) ?: return null
        val limited: Boolean = agents.any { it.profile.name == assignment.agent.profile.name && budget.limits(it) }
        return if (limited) AgentAssignment(assignment.agent, assignment.reservation, budgetNote = "실행하기 전까지 ${budget.limitReason}") else assignment
    }
}
