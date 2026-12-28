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
    private val projectCatalog: ProjectCatalog,
    private val goalGate: GoalGate,
    private val fixStarter: FixStarter,
    private val policy: FixPolicy,
    private val missingLogs: MissingLogs,
) {
    fun start(task: Task, failedCommit: String) {
        // 앞의 일을 하는 중이거나, 고치지 못해 사람을 기다린다.
        if (task.status != TaskStatus.PR_OPENED) return
        // 설정에서 뺀 저장소는 더 고치지 않는다.
        if (projectCatalog.findFor(task) == null) return
        // 시작하지 못할 것의 로그를 1분마다 읽지 않는다.
        if (task.goalId != null && goalGate.findHold(task.goalId) != null) return
        val fixes: List<TaskFix> = taskFixRepository.findAll(task.id)
        // 그만둔 것은 고친 것이 아니다. 백업에서 되살릴 때 그만둔 것은 commit이 그대로다.
        if (fixes.any { it.result != FixResult.DROPPED && it.cause is FixCause.CiFailure && it.headCommit == failedCommit }) return
        // 사람이 새로 시킨 일 때문에 실패할 수 있어 그 뒤부터 다시 센다. 사이에 낀 리뷰와 그 지적을 고친 것, 충돌 풀기는 서버가 한 것이라 건너뛴다.
        if (fixes.filter { it.cause !is FixCause.MergeReview && it.cause !is FixCause.Findings && it.cause !is FixCause.Conflict }.takeLastWhile { it.cause is FixCause.CiFailure }.size >= policy.maxFixes) return

        if (missingLogs.isRecent(task.id, failedCommit)) return
        val jobs: List<FailedJob> = ciRuns.findFailedJobs(task.repository, failedCommit)
        // 그사이 CI를 다시 돌렸다. 끝나면 다시 본다.
        if (jobs.isEmpty()) return
        // 로그가 하나도 없으면 agent가 볼 것이 없다. runner가 도중에 사라진 것이면 코드의 잘못도 아니다. 나중에 로그가 생기면 그때 시작한다.
        if (jobs.all { it.log == null }) return missingLogs.add(task.id, failedCommit)
        fixStarter.start(task, failedCommit, FixCause.CiFailure.of(jobs))
    }
}
