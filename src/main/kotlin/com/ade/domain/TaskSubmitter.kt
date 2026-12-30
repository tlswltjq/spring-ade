package com.ade.domain

import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

// 작업을 접수한다. 같은 저장소, 이슈, 범위에 진행 중인 작업이 있으면 새로 만들지 않고 그 작업을 돌려준다.
// 그 작업의 지시가 다르면 DifferentInstructionException, 에이전트가 다르면 DifferentAgentException, 먼저 끝나야 할 작업이 다르면 DifferentPriorTaskException이다.
// Goal을 나눈 이슈의 작업은 누가 맡겼든 그 Goal의 것이다. Goal의 상한과 멈춤을 따르고, 쓴 금액도 거기에 든다.
// 끝났거나 멈춘 Goal의 이슈를 사람이 새로 맡겼으면 따로 맡긴 작업이다. Goal을 멈췄다고 그 이슈를 영영 못 하게 하지 않는다.
// Goal 자신의 이슈면 GoalIssueException이다.
@Component
class TaskSubmitter(
    private val taskRepository: TaskRepository,
    private val agentReader: AgentReader,
    private val taskSequencer: TaskSequencer,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val goalRepository: GoalRepository,
    private val inquiryWithdrawer: InquiryWithdrawer,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // 다른 접수를 기다린 뒤에는 그것이 저장한 것이 보여야 한다. 기본 격리 수준에서는 기다리기 전의 것이 보일 수 있다.
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // before와 after는 작업의 저장과 한 트랜잭션에서, 그 앞과 뒤에 할 일이다. 여기서 예외가 나면 작업도 저장하지 않는다. 진행 중이던 작업을 돌려줄 때도 부른다.
    // onCreated는 새로 저장했을 때만, 저장한 바로 뒤에 부른다.
    // 적은 Goal이 일을 맡지 않으면 GoalNotRunnableException이다.
    // 전체를 한 트랜잭션으로 묶지 않는다. 저장이 유일 제약으로 실패하면 그 트랜잭션은 끝나고, 진행 중인 작업을 새로 읽어야 한다.
    fun submit(order: TaskOrder, before: () -> Unit = {}, onCreated: (Task) -> Unit = {}, after: (Task) -> Unit = {}): Submission {
        if (!canFollow(order)) throw PriorTaskRejectedException()
        // 먼저 넣어 보고, 겹치면 진행 중인 작업을 읽는다. 동시에 온 요청은 유일 제약이 하나만 통과시킨다.
        // 겹쳤는데 읽을 때는 없을 수 있다(그 사이에 그 작업이 끝났다). 그때는 한 번 더 넣어 본다.
        repeat(2) {
            try {
                val now: Instant = Instant.now(clock)
                val goalId: GoalId? = order.goalId ?: findGoal(order)
                val task = Task(
                    id = TaskId.next(),
                    repo = order.repository.name,
                    issueNumber = order.issueNumber,
                    scope = order.scope,
                    instruction = order.instruction,
                    agentName = order.agentName,
                    after = order.after.distinct(),
                    baseBranch = order.repository.baseBranch,
                    status = TaskStatus.QUEUED,
                    cancelRequested = false,
                    failureReason = null,
                    prUrl = null,
                    createdAt = now,
                    updatedAt = now,
                    projectId = order.repository.projectId,
                    revisionId = order.repository.revisionId,
                    kind = order.kind,
                    goalId = goalId,
                )
                transactionTemplate.executeWithoutResult {
                    projectGate.lockSubmissions(order.repository.ref)
                    // 설정을 읽은 뒤에 멈추거나 막혔을 수 있다.
                    if (!projectGate.lockReady(order.repository.ref)) throw RepositoryNotAllowedException()
                    // 나누는 작업(PLAN)만 Goal의 이슈로 접수한다. 이 이슈에서 Goal을 시작하는 것(GoalIssueStarter)과 차례로 하게 잠근 뒤에 본다.
                    if (order.kind == TaskKind.CHANGE && goalRepository.isGoal(order.repository.ref, order.issueNumber)) throw GoalIssueException()
                    before()
                    taskRepository.append(task)
                    onCreated(task)
                    after(task)
                    if (order.kind == TaskKind.CHANGE) inquiryWithdrawer.withdrawTriage(order.repository.ref, order.issueNumber, now)
                    // 읽은 뒤에 Goal이 멈췄을 수 있다. after가 다른 작업을 잠글 수 있어, Goal은 맨 뒤에 잠근다.
                    if (goalId != null) requireOpen(goalId, order)
                }
                return Submission(task, created = true)
            } catch (_: GoalEndedMeanwhileException) {
                // 다시 읽으면 Goal이 없는 작업이 된다.
            } catch (e: ActiveTaskExistsException) {
                val active: Task? = taskRepository.findActive(order.repository.ref, order.issueNumber, order.scope)
                if (active != null) {
                    if (active.instruction != order.instruction) {
                        throw DifferentInstructionException()
                    }
                    if (agentReader.nameOf(active) != order.agentName) {
                        throw DifferentAgentException()
                    }
                    if (!taskSequencer.isSameOrder(order.after, active.after)) {
                        throw DifferentPriorTaskException()
                    }
                    // 읽은 뒤에 끝났을 수 있다. 잠그고 다시 보아, 끝난 작업에 잇지 않는다.
                    val joined: Task? = transactionTemplate.execute {
                        // after가 다른 작업의 순서를 바꿀 수 있다. 그것을 못 본 접수가 서로를 기다리는 작업을 만들지 않게 한다.
                        projectGate.lockSubmissions(order.repository.ref)
                        before()
                        taskRepository.lock(active.id)?.takeUnless { it.status.isEnded }?.also(after)?.also { if (order.goalId != null) requireOpen(order.goalId, order) }
                    }
                    if (joined != null) return Submission(joined, created = false)
                }
            }
        }
        // 두 번 모두 겹치고 두 번 모두 그 작업이 바로 끝난 경우다. 다시 요청하면 된다.
        throw ActiveTaskExistsException()
    }

    private fun findGoal(order: TaskOrder): GoalId? {
        val projectId: ProjectId = order.repository.projectId ?: return null
        val goal: Goal = goalRepository.findIssue(projectId, order.issueNumber)?.let { goalRepository.find(it.goalId) } ?: return null
        return goal.id.takeUnless { goal.status.isEnded }
    }

    // 상한에 닿은 Goal이면 사람이 맡긴 것은 받아 두고 기다리게 한다. Goal이 맡기는 것은 받지 않는다.
    private fun requireOpen(id: GoalId, order: TaskOrder) {
        val hold: GoalHold = goalGate.lockStop(id, order.kind) ?: return
        if (order.goalId != null) throw GoalNotRunnableException()
        if (hold == GoalHold.ENDED) throw GoalEndedMeanwhileException()
    }

    private class GoalEndedMeanwhileException : RuntimeException()

    // 적은 것이 모두 앞의 작업이 될 수 있는지. 이미 있는 작업만 적을 수 있어 새 작업이 서로를 기다리게 되지는 않는다. 멈춘 작업을 대신하면서 그렇게 되는 것은 TaskSequencer.follow가 막는다.
    // 기준 branch가 다르면 병합돼도 다음 작업에 들어오지 않는다.
    // 이슈와 범위가 같으면 진행 중인 작업이 하나여야 한다는 제약 때문에, 뒤의 작업이 기다리는 동안 앞의 작업을 고치거나 다시 맡길 수 없다.
    private fun canFollow(order: TaskOrder): Boolean {
        val ids: List<TaskId> = order.after.distinct()
        val priors: List<Task> = if (ids.isEmpty()) emptyList() else taskRepository.findAll(ids)
        return priors.size == ids.size && priors.all { prior ->
            prior.kind != TaskKind.REVIEW && prior.repository.key == order.repository.ref.key && prior.baseBranch == order.repository.baseBranch &&
                (prior.issueNumber != order.issueNumber || prior.scope != order.scope)
        }
    }
}
