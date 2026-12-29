package com.ade.domain

import com.ade.storage.GoalRepository
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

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
    private val goalGate: GoalGate,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val inquiryWithdrawer: InquiryWithdrawer,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    // 접수를 기다린 뒤에는 그것이 저장한 것이 보여야 한다(TaskSubmitter와 같다).
    private val transactionTemplate = TransactionTemplate(transactionManager).apply { isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED }

    // 동시에 여러 번 와도 하나만 옮긴다. TaskMover가 DB의 상태를 보고 옮긴다.
    // leavesGoal은 사람이 다시 맡겼다는 뜻이다. `ade` 라벨로 시작한 작업이면 라벨에서 푼다. Goal이 끝났거나 멈췄으면 거기서 빼, 따로 맡긴 작업으로 한다. 서버가 다시 시키는 것이면 받지 않는다.
    fun retry(id: TaskId, leavesGoal: Boolean = false): Task {
        // 트랜잭션 밖에서 읽는다. 안에서 먼저 읽으면, 잠금을 기다린 뒤에 다시 읽어도 JPA가 기다리기 전의 것을 돌려준다.
        val repository: RepositoryRef = taskReader.read(id).repository
        return checkNotNull(
            transactionTemplate.execute {
                // 접수와 차례로 한다. 함께 하면 서로 바꾼 순서를 못 보고, 서로를 기다리는 작업들을 만들 수 있다(TaskSequencer.follow). 그 이슈에서 Goal을 시작하는 것(GoalIssueStarter)과도 차례로 한다. 작업을 잠그기 전에 부른다.
                projectGate.lockSubmissions(repository)
                requeue(taskReader.read(id), leavesGoal)
            },
        )
    }

    private fun requeue(task: Task, leavesGoal: Boolean): Task {
        // 실행 중인 작업도 QUEUED로 옮길 수 있다(InterruptedTaskRecoverer). 그래서 여기서 따로 막는다.
        if (task.status != TaskStatus.FAILED && task.status != TaskStatus.CANCELED) throw TaskNotRetryableException()
        // 멈춰 둔 프로젝트면 기다리게 해 두고, 다시 시작하면 꺼낸다. 막힌 것은 받지 않는다.
        if (!projectGate.lockWritable(task.repository)) throw RepositoryNotAllowedException()
        // 작업이 멈춘 뒤에 그 이슈에서 Goal을 시작했다. 같은 일을 둘이 하지 않게 한다.
        if (task.kind == TaskKind.CHANGE && goalRepository.isGoal(task.repository, task.issueNumber)) throw GoalIssueException()
        // 접수한 뒤 설정에서 뺀 저장소일 수 있다.
        val repository: TargetRepository = projectCatalog.getFor(task)
        try {
            // 사람이 다시 시켰으므로 쓴 금액을 새로 센다.
            val retried: Task = taskMover.move(task, TaskStatus.QUEUED)
            taskRepository.restartBudget(task.id)
            // 라벨을 떼어 취소한 작업일 수 있다. 다시 시도한 것을 라벨이 없다고 또 취소하지 않는다.
            if (leavesGoal) issueAssignmentRepository.release(task.id, Instant.now(clock))
            if (task.kind == TaskKind.CHANGE) inquiryWithdrawer.withdrawTriage(task.repository, task.issueNumber, Instant.now(clock))
            repository.revisionId?.let { taskRepository.pinRevision(task.id, it) }
            // 새로 맡긴 작업도 멈춰 이 작업으로 돌아왔을 수 있다. 그 작업을 기다리던 것들이 이 작업을 기다리게 한다.
            taskSequencer.follow(retried)
            // follow가 다른 작업을 잠글 수 있어, Goal은 맨 뒤에 잠근다.
            if (retried.goalId != null) requireGoal(retried, retried.goalId, leavesGoal)
            return checkNotNull(taskRepository.find(task.id))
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
        when {
            task.kind == TaskKind.PLAN -> if (goalGate.isPlanOver(task, goal)) throw TaskNotRetryableException()
            goal == null || goal.status.isEnded -> if (leavesGoal) taskRepository.leaveGoal(task.id) else throw TaskNotRetryableException()
        }
    }
}
