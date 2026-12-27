package com.ade.domain

import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 작업 공간에서 검증 하나를 실행한다. agent가 고친 것을 내보내기 전(ChangeVerifier)과 병합 전 리뷰(ReviewVerifier)가 함께 쓴다.
@Component
@ConditionalOnWorker
class TaskChecks(
    private val workspaceManager: WorkspaceManager,
    private val checkRunner: CheckRunner,
    private val outageWaiter: OutageWaiter,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // advice는 끝내 받지 못했을 때 사람이 할 수 있는 일이다.
    // 그 폴더가 없어 실행하지 않았으면 null이다. 라이브러리를 받는 곳에 닿지 않으면 기다렸다가 다시 하고, 끝내 받지 못했으면 DownloadUnavailableException이다. 코드가 잘못됐는지는 아직 모른다.
    fun run(claimed: ClaimedTask, repository: TargetRepository, run: CheckRun, advice: String): CheckResult? =
        outageWaiter.run({ claimed.cancel.isReceived }) { runOnce(claimed, repository, run, advice) }

    private fun runOnce(claimed: ClaimedTask, repository: TargetRepository, run: CheckRun, advice: String): CheckResult? {
        val task: Task = claimed.task
        val result: CheckResult? = checkRunner.run(claimed.attempt, workspaceManager.get(task), repository.runtime, run, claimed.cancel)
        log.info("검증: task={} {}에서 {} -> {}", task.id.value, run.directory, run.command, outcome(result))
        if (result?.passed == false && !claimed.cancel.isReceived && CheckOutput(result.output).isDownloadFailure) {
            throw DownloadUnavailableException(describe("검증에 쓸 라이브러리를 받지 못했습니다. $advice", run, result))
        }
        return result
    }

    private fun outcome(result: CheckResult?): String = when {
        result == null -> "폴더가 없어 실행하지 않음"
        result.passed -> "통과"
        else -> result.reason.orEmpty()
    }

    companion object {
        // 작업의 실패 이유는 1000자까지 저장한다. 명령과 이유를 적을 자리를 남긴다.
        private const val MAX_OUTPUT_LENGTH = 700
        private const val MAX_COMMAND_LENGTH = 150

        // 실패를 사람에게 알리는 글.
        fun describe(message: String, run: CheckRun, failed: CheckResult): String =
            "$message ${run.directory}에서 ${run.command.take(MAX_COMMAND_LENGTH)}: ${failed.reason}\n${CheckOutput(failed.output).summary(MAX_OUTPUT_LENGTH)}"

        // 실행한 검증의 기록. 폴더가 없어 실행하지 않았으면 result가 null이다.
        fun recordOf(run: CheckRun, result: CheckResult?): CheckRecord = when {
            result == null -> CheckRecord(run.directory, run.command, CheckOutcome.SKIPPED)
            result.passed -> CheckRecord(run.directory, run.command, CheckOutcome.PASSED)
            else -> CheckRecord(run.directory, run.command, CheckOutcome.FAILED, result.reason)
        }
    }
}
