package com.ade.domain

import com.ade.storage.GoalRepository
import com.ade.storage.TaskRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

// 실패했거나 취소한 작업을 다시 기다리게 한다. 새 작업을 만들지 않아 branch와 PR이 하나로 유지된다. 어디부터 할지는 꺼낼 때 정한다(TaskClaimer).
@Component
class TaskRetrier(
    private val taskReader: TaskReader,
    private val projectCatalog: ProjectCatalog,
    private val projectGate: ProjectGate,
    private val taskMover: TaskMover,
    private val taskSequencer: TaskSequencer,
    private val taskRepository: TaskRepository,
    private val goalRepository: GoalRepository,
) {
    // 동시에 여러 번 와도 하나만 옮긴다. TaskMover가 DB의 상태를 보고 옮긴다.
    // leavesGoal은 사람이 다시 맡겼다는 뜻이다. Goal이 끝났거나 멈췄으면 거기서 빼, 따로 맡긴 작업으로 한다. 서버가 다시 시키는 것이면 받지 않는다.
    @Transactional
    fun retry(id: TaskId, leavesGoal: Boolean = false): Task {
        val task: Task = taskReader.read(id)
        // 실행 중인 작업도 QUEUED로 옮길 수 있다(InterruptedTaskRecoverer). 그래서 여기서 따로 막는다.
        if (task.status != TaskStatus.FAILED && task.status != TaskStatus.CANCELED) throw TaskNotRetryableException()
        // 멈춰 둔 프로젝트면 기다리게 해 두고, 다시 시작하면 꺼낸다. 막힌 것은 받지 않는다.
        if (!projectGate.lockWritable(task.repository)) throw RepositoryNotAllowedException()
        // 접수한 뒤 설정에서 뺀 저장소일 수 있다.
        val repository: TargetRepository = projectCatalog.getFor(task)
        try {
            // 사람이 다시 시켰으므로 쓴 금액을 새로 센다.
            val retried: Task = taskMover.move(task, TaskStatus.QUEUED)
            taskRepository.restartBudget(id)
            repository.revisionId?.let { taskRepository.pinRevision(id, it) }
            // 새로 맡긴 작업도 멈춰 이 작업으로 돌아왔을 수 있다. 그 작업을 기다리던 것들이 이 작업을 기다리게 한다.
            taskSequencer.follow(retried)
            // follow가 다른 작업을 잠글 수 있어, Goal은 맨 뒤에 잠근다.
            if (retried.goalId != null) requireGoal(retried, retried.goalId, leavesGoal)
            return checkNotNull(taskRepository.find(id))
        } catch (e: IllegalTaskTransitionException) {
            // 그사이 다른 요청이 먼저 옮겼다.
            throw TaskNotRetryableException()
        } catch (e: ActiveTaskExistsException) {
            throw AnotherTaskActiveException()
        }
    }

    // 할 수 없으면 TaskNotRetryableException이고, 앞에서 바꾼 것은 되돌아간다.
    private fun requireGoal(task: Task, goalId: GoalId, leavesGoal: Boolean) {
        val goal: Goal? = goalRepository.lock(goalId)
        val isEnded: Boolean = goal == null || goal.status.isEnded
        when {
            // 지난 바퀴를 다시 나누면 이미 나눈 이슈와 겹친다.
            task.kind == TaskKind.PLAN -> if (isEnded || !decides(task, goal?.round)) throw TaskNotRetryableException()
            isEnded -> if (leavesGoal) taskRepository.leaveGoal(task.id) else throw TaskNotRetryableException()
        }
    }

    // 그 바퀴를 정할 작업이고 아직 정하지 않았는지.
    private fun decides(task: Task, round: Int?): Boolean = goalRepository.findRound(task.id)?.let { it.awaitsPlan && it.number == round } == true
}
