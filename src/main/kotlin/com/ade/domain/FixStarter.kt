package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskFixRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// CI가 실패한 PR의 작업을 다시 기다리게 한다. 같은 commit의 실패는 한 번만 고친다.
@Component
@ConditionalOnWorker
class FixStarter(
    private val taskFixRepository: TaskFixRepository,
    private val taskMover: TaskMover,
    private val ciRuns: CiRuns,
    private val targetRepositories: TargetRepositories,
    private val policy: FixPolicy,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    fun start(task: Task, failedCommit: String) {
        // 앞의 실패를 고치는 중이거나, 고치지 못해 사람을 기다린다.
        if (task.status != TaskStatus.PR_OPENED) return
        // 설정에서 뺀 저장소는 더 고치지 않는다.
        if (targetRepositories.find(task.repo) == null) return
        val fixes: List<TaskFix> = taskFixRepository.findAll(task.id)
        if (fixes.size >= policy.maxFixes || fixes.any { it.headCommit == failedCommit }) return

        val jobs: List<FailedJob> = ciRuns.findFailedJobs(task.repo, failedCommit)
        if (jobs.isEmpty()) return
        val now: Instant = Instant.now(clock)
        val fix = TaskFix(task.id, fixes.size + 1, failedCommit, jobs.joinToString { it.name }, describe(jobs), now, result = null, finishedAt = null)
        try {
            // 상태를 먼저 바꿔 작업의 행을 잠근다. 다른 일이 먼저 시작됐으면 여기서 멈춘다.
            transactionTemplate.executeWithoutResult {
                taskMover.startFix(task, fix.number)
                taskFixRepository.append(fix)
            }
            log.info("CI가 실패해 고친다: task={}, commit={}, job={}", task.id.value, failedCommit, fix.failedJobs)
        } catch (e: ActiveTaskExistsException) {
            // 끝나면 다음에 볼 때 시작한다.
            log.info("같은 이슈의 다른 작업이 진행 중이라 CI 실패를 아직 고치지 않는다: task={}", task.id.value)
        }
    }

    private fun describe(jobs: List<FailedJob>): String = jobs.joinToString("\n\n") { job ->
        "[${job.name}${job.step?.let { " / $it" }.orEmpty()}]\n${job.log}"
    }
}
