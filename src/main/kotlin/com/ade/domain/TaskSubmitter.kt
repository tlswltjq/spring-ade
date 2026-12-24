package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Component

// 작업을 접수한다. 같은 저장소, 이슈, 범위에 진행 중인 작업이 있으면 새로 만들지 않고 그 작업을 돌려준다.
// 그 작업의 지시가 다르면 DifferentInstructionException, 에이전트가 다르면 DifferentAgentException이다.
@Component
class TaskSubmitter(
    private val taskRepository: TaskRepository,
    private val agentReader: AgentReader,
    private val clock: Clock,
) {
    // 트랜잭션을 열지 않는다. 저장이 유일 제약으로 실패하면 그 트랜잭션은 끝나고, 진행 중인 작업을 새로 읽어야 한다.
    fun submit(order: TaskOrder): Submission {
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
                    baseBranch = order.repository.baseBranch,
                    status = TaskStatus.QUEUED,
                    cancelRequested = false,
                    failureReason = null,
                    prUrl = null,
                    createdAt = now,
                    updatedAt = now,
                )
                taskRepository.append(task)
                return Submission(task, created = true)
            } catch (e: ActiveTaskExistsException) {
                val active: Task? = taskRepository.findActive(order.repository.name, order.issueNumber, order.scope)
                if (active != null) {
                    if (active.instruction != order.instruction) {
                        throw DifferentInstructionException()
                    }
                    if (agentReader.nameOf(active) != order.agentName) {
                        throw DifferentAgentException()
                    }
                    return Submission(active, created = false)
                }
            }
        }
        // 두 번 모두 겹치고 두 번 모두 그 작업이 바로 끝난 경우다. 다시 요청하면 된다.
        throw ActiveTaskExistsException()
    }
}
