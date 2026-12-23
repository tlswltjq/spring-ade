package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// agent가 고친 것을 서버가 직접 확인한다. agent가 테스트를 통과했다고 한 말은 믿지 않는다.
@Component
@ConditionalOnWorker
class ChangeVerifier(
    private val targetRepositories: TargetRepositories,
    private val workspaceManager: WorkspaceManager,
    private val checkRunner: CheckRunner,
    private val taskMover: TaskMover,
    private val workspaceCleaner: WorkspaceCleaner,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 통과한 실행을 돌려준다. 바뀐 폴더에 맞는 것이 없으면 비어 있다.
    // 하나라도 통과하지 못하면 작업을 FAILED로 끝내고 null을 돌려준다.
    fun verify(claimed: ClaimedTask): List<CheckRun>? {
        val task: Task = claimed.task
        val failure: String = try {
            val repository: TargetRepository = targetRepositories.get(task.repo)
            val changedFiles: List<String> = workspaceManager.changedFiles(task)
            val runs: List<CheckRun> = if (changedFiles.isEmpty()) emptyList() else repository.checks.flatMap { it.runsFor(changedFiles) }
            firstFailure(claimed.attempt, workspaceManager.get(task), repository.image, runs) ?: return runs
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("검증을 실행하지 못했다: task={}", task.id.value, e)
            "검증을 실행하지 못했습니다."
        }
        taskMover.move(task, TaskStatus.FAILED, failureReason = failure)
        workspaceCleaner.clean(task)
        return null
    }

    private fun firstFailure(attempt: TaskAttempt, workspace: Workspace, image: String, runs: List<CheckRun>): String? {
        runs.forEach { run ->
            val result: CheckResult = checkRunner.run(attempt, workspace, image, run)
            log.info("검증: task={} {}에서 {} -> {}", attempt.taskId.value, run.directory, run.command, result.reason ?: "통과")
            if (!result.passed) {
                return "검증에 실패했습니다. ${run.directory}에서 ${run.command}: ${result.reason}\n${result.output.takeLast(MAX_OUTPUT_LENGTH)}"
            }
        }
        return null
    }

    companion object {
        // 작업의 실패 이유는 1000자까지 저장한다. 명령과 이유를 적을 자리를 남긴다.
        private const val MAX_OUTPUT_LENGTH = 700
    }
}
