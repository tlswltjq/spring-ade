package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskFixRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// PR을 연 작업을, 그 PR을 고치는 일로 다시 기다리게 한다. 무엇을 고칠지는 CiFixStarter와 ReviewFixStarter, ConflictFixStarter가 정한다.
// Goal이 멈추거나 상한에 닿았으면 그 PR에 서버가 스스로 하는 일은 시작하지 않는다. 사람이 댓글로 시킨 것은 한다.
@Component
@ConditionalOnWorker
class FixStarter(
    private val taskRepository: TaskRepository,
    private val taskFixRepository: TaskFixRepository,
    private val taskMover: TaskMover,
    private val projectCatalog: ProjectCatalog,
    private val projectGate: ProjectGate,
    private val goalGate: GoalGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // headCommit은 PR의 마지막 commit이다. 시작했으면 true다.
    fun start(task: Task, headCommit: String, cause: FixCause): Boolean {
        val goalId: GoalId? = task.goalId.takeUnless { cause is FixCause.ReviewRequest }
        if (goalId != null && goalGate.findHold(goalId) != null) return false
        val fix = TaskFix(task.id, task.fixNumber + 1, headCommit, cause, Instant.now(clock), result = null, finishedAt = null)
        return try {
            // 상태를 먼저 바꿔 작업의 행을 잠근다. 다른 일이 먼저 시작됐으면 여기서 멈춘다.
            val started: Boolean = transactionTemplate.execute { status ->
                // PR을 읽는 사이에 프로젝트가 멈추거나 막혔을 수 있다.
                if (!projectGate.lockReady(task.repository)) return@execute false
                taskMover.startFix(task, fix.number)
                // CI 실패는 서버가 스스로 고치는 것이라, 앞에서 쓴 금액에 이어서 센다.
                if (cause is FixCause.ReviewRequest) taskRepository.restartBudget(task.id)
                taskFixRepository.append(fix)
                projectCatalog.findFor(task)?.revisionId?.let { taskRepository.pinRevision(task.id, it) }
                // 읽은 뒤에 Goal이 멈췄을 수 있다. 작업을 잠근 뒤에 보고, 멈췄으면 앞에서 바꾼 것을 되돌린다.
                if (goalId != null && goalGate.lockStop(goalId) != null) {
                    status.setRollbackOnly()
                    return@execute false
                }
                true
            }
            if (!started) return false
            log.info("PR을 고친다: task={}, commit={}, 이유={}", task.id.value, headCommit, cause.kind)
            true
        } catch (e: ActiveTaskExistsException) {
            // 끝나면 다음에 볼 때 시작한다.
            log.info("같은 이슈의 다른 작업이 진행 중이라 PR을 아직 고치지 않는다: task={}", task.id.value)
            false
        }
    }
}
