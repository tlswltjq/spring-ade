package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 작업을 접수한다. 같은 저장소, 이슈, 범위에 진행 중인 작업이 있으면 새로 만들지 않고 그 작업을 돌려준다.
// 그 작업의 지시가 다르면 DifferentInstructionException, 에이전트가 다르면 DifferentAgentException, 먼저 끝나야 할 작업이 다르면 DifferentPriorTaskException이다.
@Component
class TaskSubmitter(
    private val taskRepository: TaskRepository,
    private val agentReader: AgentReader,
    private val taskSequencer: TaskSequencer,
    private val projectGate: ProjectGate,
    private val clock: Clock,
    private val transactionTemplate: TransactionTemplate,
) {
    // before와 after는 작업의 저장과 한 트랜잭션에서, 그 앞과 뒤에 할 일이다. 여기서 예외가 나면 작업도 저장하지 않는다. 진행 중이던 작업을 돌려줄 때도 부른다.
    // 전체를 한 트랜잭션으로 묶지 않는다. 저장이 유일 제약으로 실패하면 그 트랜잭션은 끝나고, 진행 중인 작업을 새로 읽어야 한다.
    fun submit(order: TaskOrder, before: () -> Unit = {}, after: (Task) -> Unit = {}): Submission {
        if (order.after != null && !canFollow(order, order.after)) throw PriorTaskRejectedException()
        // 먼저 넣어 보고, 겹치면 진행 중인 작업을 읽는다. 동시에 온 요청은 유일 제약이 하나만 통과시킨다.
        // 겹쳤는데 읽을 때는 없을 수 있다(그 사이에 그 작업이 끝났다). 그때는 한 번 더 넣어 본다.
        repeat(2) {
            try {
                val now: Instant = Instant.now(clock)
                val task = Task(
                    id = TaskId("tsk_" + UUID.randomUUID().toString().replace("-", "")),
                    repo = order.repository.name,
                    issueNumber = order.issueNumber,
                    scope = order.scope,
                    instruction = order.instruction,
                    agentName = order.agentName,
                    after = order.after,
                    baseBranch = order.repository.baseBranch,
                    status = TaskStatus.QUEUED,
                    cancelRequested = false,
                    failureReason = null,
                    prUrl = null,
                    createdAt = now,
                    updatedAt = now,
                    projectId = order.repository.projectId,
                    revisionId = order.repository.revisionId,
                )
                transactionTemplate.executeWithoutResult {
                    // 설정을 읽은 뒤에 멈추거나 막혔을 수 있다.
                    if (!projectGate.lockReady(order.repository.ref)) throw RepositoryNotAllowedException()
                    before()
                    taskRepository.append(task)
                    after(task)
                }
                return Submission(task, created = true)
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
                        before()
                        taskRepository.lock(active.id)?.takeUnless { it.status.isEnded }?.also(after)
                    }
                    if (joined != null) return Submission(joined, created = false)
                }
            }
        }
        // 두 번 모두 겹치고 두 번 모두 그 작업이 바로 끝난 경우다. 다시 요청하면 된다.
        throw ActiveTaskExistsException()
    }

    // 기준 branch가 다르면 병합돼도 다음 작업에 들어오지 않는다.
    // 이슈와 범위가 같으면 진행 중인 작업이 하나여야 한다는 제약 때문에, 뒤의 작업이 기다리는 동안 앞의 작업을 고치거나 다시 맡길 수 없다.
    private fun canFollow(order: TaskOrder, after: TaskId): Boolean {
        val prior: Task = taskRepository.find(after) ?: return false
        return prior.repository.key == order.repository.ref.key && prior.baseBranch == order.repository.baseBranch &&
            (prior.issueNumber != order.issueNumber || prior.scope != order.scope)
    }
}
