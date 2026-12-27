package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskFixRepository
import org.springframework.stereotype.Component

// 기준 branch와 충돌한 Goal의 PR을 풀기 시작한다. 같은 commit의 충돌은 한 번만 푼다.
// 다른 PR은 사람이 "/ade"로 시킬 때만 푼다(ReviewFixStarter). PR 하나를 병합할 때마다 남은 PR 수만큼 agent를 실행하게 되기 때문이다. Goal은 상한이 있고, 풀지 않으면 다음 이슈까지 멈춘다.
@Component
@ConditionalOnWorker
class ConflictFixStarter(
    private val taskFixRepository: TaskFixRepository,
    private val projectCatalog: ProjectCatalog,
    private val fixStarter: FixStarter,
    private val policy: FixPolicy,
) {
    // now는 방금 GitHub에서 읽은 열린 PR이다. 시작했으면 true다.
    fun start(task: Task, now: PullRequestSnapshot): Boolean {
        // GitHub가 아직 계산하지 않았으면 다음에 본다.
        if (task.goalId == null || now.conflicted != true) return false
        // 앞의 일을 하는 중이거나, 고치지 못해 사람을 기다린다.
        if (task.status != TaskStatus.PR_OPENED) return false
        // 합치는 것은 작업을 맡길 때의 기준 branch다. 사람이 바꿨으면 풀리지 않는다.
        if (now.baseBranch != task.baseBranch || projectCatalog.findFor(task) == null) return false
        val fixes: List<TaskFix> = taskFixRepository.findAll(task.id)
        if (fixes.any { it.result != FixResult.DROPPED && it.cause is FixCause.Conflict && it.headCommit == now.headCommit }) return false
        // 풀어도 다른 PR이 병합되면 또 충돌할 수 있다. 사람이 새로 시켰으면 그 뒤부터 다시 센다.
        if (fixes.takeLastWhile { it.cause !is FixCause.ReviewRequest }.count { it.cause is FixCause.Conflict } >= policy.maxFixes) return false
        return fixStarter.start(task, now.headCommit, FixCause.Conflict)
    }
}
