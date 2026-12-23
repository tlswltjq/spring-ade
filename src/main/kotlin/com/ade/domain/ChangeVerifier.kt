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
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 통과한 실행을 돌려준다. 바뀐 폴더에 맞는 것이 없으면 비어 있다.
    // 하나라도 통과하지 못하면 작업을 FAILED로 끝내고 null을 돌려준다. 작업 공간은 지우지 않는다. agent가 고친 파일이 거기에만 있다.
    fun verify(claimed: ClaimedTask): List<CheckRun>? {
        val task: Task = claimed.task
        val failure: String = try {
            val repository: TargetRepository = targetRepositories.get(task.repo)
            val changedFiles: List<String> = workspaceManager.changedFiles(task)
            val runs: List<CheckRun> = if (changedFiles.isEmpty()) emptyList() else repository.checks.flatMap { it.runsFor(changedFiles) }
            if (runs.isEmpty()) return emptyList()
            // agent가 build한 결과나 commit에 들어가지 않는 파일 덕분에 통과하지 않게 한다.
            workspaceManager.removeIgnoredFiles(task)

            val passed: MutableList<CheckRun> = mutableListOf()
            val failed: String? = runs.firstNotNullOfOrNull { run ->
                val result: CheckResult? = checkRunner.run(claimed.attempt, workspaceManager.get(task), repository.image, run)
                log.info("검증: task={} {}에서 {} -> {}", task.id.value, run.directory, run.command, outcome(result))
                if (result?.passed == true) passed += run
                if (result?.passed == false) failure(run, result) else null
            }
            failed ?: return passed
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("검증을 실행하지 못했다: task={}", task.id.value, e)
            "검증을 실행하지 못했습니다."
        }
        taskMover.move(task, TaskStatus.FAILED, failureReason = failure)
        return null
    }

    private fun outcome(result: CheckResult?): String = when {
        result == null -> "폴더가 없어 실행하지 않음"
        result.passed -> "통과"
        else -> result.reason.orEmpty()
    }

    private fun failure(run: CheckRun, failed: CheckResult): String =
        "검증에 실패했습니다. ${run.directory}에서 ${run.command}: ${failed.reason}\n${failed.output.takeLast(MAX_OUTPUT_LENGTH)}"

    companion object {
        // 작업의 실패 이유는 1000자까지 저장한다. 명령과 이유를 적을 자리를 남긴다.
        private const val MAX_OUTPUT_LENGTH = 700
    }
}
