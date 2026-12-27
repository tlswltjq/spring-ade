package com.ade.domain

import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 바꿀 것이 없다고 끝났지만 서버가 확인하지 못한 작업을 사람이 끝난 것으로 한다. 그 작업을 기다리던 작업이 시작할 수 있게 된다.
@Component
class NoChangeAcceptor(
    private val taskRepository: TaskRepository,
    private val projectGate: ProjectGate,
    private val clock: Clock,
) {
    // by는 사람의 GitHub 이름이다. 이미 끝난 것으로 했으면 그대로 두고, 그럴 작업이 아니면 TaskNotAcceptableException이다.
    @Transactional
    fun accept(id: TaskId, by: String?): Task {
        // 동시에 여러 번 와도 하나만 바뀐다. 바꾸지 못했으면 잠그고 지금의 값을 읽어, 이미 끝난 것으로 한 것인지 본다.
        taskRepository.acceptNoChange(id, by, Instant.now(clock))
        val task: Task = taskRepository.lock(id) ?: throw TaskNotFoundException()
        // 멈춰 둔 프로젝트면 받아 두고, 다시 시작하면 뒤의 작업을 꺼낸다. 막힌 것은 받지 않고, 앞에서 바꾼 것은 되돌아간다. 작업을 먼저 잠근다.
        if (!projectGate.lockWritable(task.repository)) throw RepositoryNotAllowedException()
        return task.takeIf { it.noChange?.result == NoChangeResult.ACCEPTED } ?: throw TaskNotAcceptableException()
    }
}
