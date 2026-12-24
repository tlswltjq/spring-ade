package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskFixRepository
import org.springframework.stereotype.Component

// CI가 실패한 PR을 고치기 시작한다. 같은 commit의 실패는 한 번만 고친다.
@Component
@ConditionalOnWorker
class CiFixStarter(
    private val taskFixRepository: TaskFixRepository,
    private val ciRuns: CiRuns,
    private val targetRepositories: TargetRepositories,
    private val fixStarter: FixStarter,
    private val policy: FixPolicy,
) {
    fun start(task: Task, failedCommit: String) {
        // 앞의 일을 하는 중이거나, 고치지 못해 사람을 기다린다.
        if (task.status != TaskStatus.PR_OPENED) return
        // 설정에서 뺀 저장소는 더 고치지 않는다.
        if (targetRepositories.find(task.repo) == null) return
        val fixes: List<TaskFix> = taskFixRepository.findAll(task.id)
        if (fixes.any { it.cause is FixCause.CiFailure && it.headCommit == failedCommit }) return
        // 사람이 새로 시킨 일 때문에 실패할 수 있어 그 뒤부터 다시 센다.
        if (fixes.takeLastWhile { it.cause is FixCause.CiFailure }.size >= policy.maxFixes) return

        val jobs: List<FailedJob> = ciRuns.findFailedJobs(task.repo, failedCommit)
        if (jobs.isEmpty()) return
        fixStarter.start(task, failedCommit, FixCause.CiFailure(jobs.joinToString { it.name }, describe(jobs)))
    }

    private fun describe(jobs: List<FailedJob>): String = jobs.joinToString("\n\n") { job ->
        "[${job.name}${job.step?.let { " / $it" }.orEmpty()}]\n${job.log}"
    }
}
