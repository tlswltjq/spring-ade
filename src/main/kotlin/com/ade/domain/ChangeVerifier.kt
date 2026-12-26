package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// agent가 고친 것을 서버가 직접 확인한다. agent가 테스트를 통과했다고 한 말은 믿지 않는다.
@Component
@ConditionalOnWorker
class ChangeVerifier(
    private val targetRepositories: TargetRepositories,
    private val workspaceManager: WorkspaceManager,
    private val checkRunner: CheckRunner,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val attemptRejecter: AttemptRejecter,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 모두 통과하면 통과한 검증을 시도에 저장하고 true다. 바뀐 폴더에 맞는 것이 없으면 통과한 것으로 보고 빈 목록을 저장한다.
    // 하나라도 통과하지 못하면 작업을 FAILED로, 취소를 받았으면 CANCELED로 끝내고 false다. 작업 공간은 지우지 않는다. agent가 고친 파일이 거기에만 있다.
    fun verify(claimed: ClaimedTask): Boolean {
        val task: Task = claimed.task
        val passed: MutableList<PassedCheck> = mutableListOf()
        val failure: String? = try {
            val repository: TargetRepository = targetRepositories.get(task.repo)
            val changedFiles: List<String> = workspaceManager.changedFiles(task)
            val runs: List<CheckRun> = if (changedFiles.isEmpty()) emptyList() else repository.checks.flatMap { it.runsFor(changedFiles) }
            // agent가 build한 결과나 commit에 들어가지 않는 파일 덕분에 통과하지 않게 한다.
            if (runs.isNotEmpty()) workspaceManager.removeIgnoredFiles(task)

            runs.firstNotNullOfOrNull { run ->
                val result: CheckResult? = checkRunner.run(claimed.attempt, workspaceManager.get(task), repository.runtime, run, claimed.cancel)
                log.info("검증: task={} {}에서 {} -> {}", task.id.value, run.directory, run.command, outcome(result))
                if (result?.passed == true) passed += PassedCheck(run.directory, run.command)
                if (result?.passed == false) failure(run, result) else null
            }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("검증을 실행하지 못했다: task={}", task.id.value, e)
            taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.CHECK_NOT_RUN, "검증을 실행하지 못했습니다."))
            return false
        }
        // 멈춘 검증은 agent의 결과가 잘못된 것이 아니다. 다시 맡기면 검증부터 한다.
        if (claimed.cancel.isReceived) {
            taskMover.move(task, TaskStatus.CANCELED)
            return false
        }
        if (failure != null) {
            attemptRejecter.reject(claimed.task, TaskFailure(FailureCause.CHECK_FAILED, failure))
            return false
        }
        transactionTemplate.executeWithoutResult { taskAttemptRepository.saveChecks(claimed.attempt.id, passed) }
        return true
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
