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
    private val projectCatalog: ProjectCatalog,
    private val workspaceManager: WorkspaceManager,
    private val agentContainers: AgentContainers,
    private val checkRunner: CheckRunner,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val failedCheckRecorder: FailedCheckRecorder,
    private val noChangeExaminer: NoChangeExaminer,
    private val outageWaiter: OutageWaiter,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 모두 통과하면 통과한 검증을 시도에 저장하고 돌려준다. 바뀐 파일에 맞는 것이 없으면 통과한 것으로 보고 빈 목록을 저장한다.
    // 하나라도 통과하지 못하면 이어서 고치게 하거나 FAILED로 끝내고(FailedCheckRecorder), 취소를 받았으면 CANCELED로 끝내고 null이다.
    // agent가 아무것도 바꾸지 않았으면 근거로 든 파일에 맞는 것을 실행한다. 이때 실패한 것은 작업의 실패가 아니라 확인하지 못한 것이다(NoChangeExaminer).
    // 작업 공간은 지우지 않는다. agent가 고친 파일이 거기에만 있다.
    fun verify(claimed: ClaimedTask): Verification? {
        val task: Task = claimed.task
        val passed: MutableList<PassedCheck> = mutableListOf()
        var changedFiles: List<String> = emptyList()
        var editedFiles: List<String> = emptyList()
        var unresolved: List<String> = emptyList()
        var noChange: NoChangeCase? = null
        val failed: FailedCheck? = try {
            val repository: TargetRepository = projectCatalog.getFor(task)
            changedFiles = workspaceManager.changedFiles(task)
            noChange = noChangeExaminer.examine(claimed, changedFiles)
            editedFiles = if (noChange == null) workspaceManager.editedFiles(task) else emptyList()
            // 표시가 남은 파일로는 검증해 볼 것이 없다. agent가 답만 했으면 충돌도 그대로 두고 push하지 않는다.
            if (noChange == null && changedFiles.isNotEmpty()) unresolved = workspaceManager.findConflict(task)?.unresolvedFiles.orEmpty()
            val runs: List<CheckRun> = if (unresolved.isEmpty()) repository.checkRunsFor(noChange?.files ?: changedFiles) else emptyList()
            // agent가 build한 결과나 commit에 들어가지 않는 파일 덕분에 통과하지 않게 한다.
            if (runs.isNotEmpty()) {
                if (noChange != null) noChangeExaminer.mark(claimed.attempt.id)
                workspaceManager.removeIgnoredFiles(task)
                // 보통은 이미 있다(TaskPreparer). 서버를 새 버전으로 다시 켜 검증부터 이어 가는 작업이면 여기서 설치한다.
                agentContainers.prepare(repository.runtime, claimed.cancel)
            }

            if (claimed.cancel.isReceived) null
            else runs.firstNotNullOfOrNull { run ->
                val result: CheckResult? = outageWaiter.run({ claimed.cancel.isReceived }) { runOnce(claimed, repository, run) }
                if (result?.passed == true) passed += PassedCheck(run.directory, run.command)
                if (result?.passed == false) FailedCheck(run, result) else null
            }
        } catch (e: DownloadUnavailableException) {
            // agent의 결과는 버리지 않는다. 다시 맡기면 agent를 실행하지 않고 검증부터 한다.
            when {
                claimed.cancel.isReceived -> taskMover.move(task, TaskStatus.CANCELED)
                else -> taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.CHECK_NOT_RUN, e.message.orEmpty()))
            }
            return null
        } catch (e: TaskPreparationException) {
            log.error("검증할 환경을 준비하지 못했다: task={}", task.id.value, e)
            taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.CHECK_NOT_RUN, "검증을 실행하지 못했습니다. ${e.reason}"))
            return null
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("검증을 실행하지 못했다: task={}", task.id.value, e)
            taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.CHECK_NOT_RUN, "검증을 실행하지 못했습니다."))
            return null
        }
        // 멈춘 검증은 agent의 결과가 잘못된 것이 아니다. 다시 맡기면 검증부터 한다.
        if (claimed.cancel.isReceived) {
            taskMover.move(task, TaskStatus.CANCELED)
            return null
        }
        if (unresolved.isNotEmpty()) {
            val reason = "기준 branch와의 충돌을 다 풀지 않았습니다. 충돌한 곳의 표시가 남아 있습니다: ${unresolved.joinToString(limit = MAX_FILES)}"
            failedCheckRecorder.record(claimed.attempt, task, reason.take(MAX_REASON_LENGTH), reason)
            return null
        }
        if (failed != null) {
            if (noChange != null) return Verification(noChange.conclude(passed, describe("", failed.run, failed.result).trim()))
            discardLeftovers(task, editedFiles)
            val output = "${failed.run.directory}에서 ${failed.run.command}: ${failed.result.reason}\n${CheckOutput(failed.result.output).summary(MAX_AGENT_OUTPUT_LENGTH)}"
            failedCheckRecorder.record(claimed.attempt, task, describe("검증에 실패했습니다.", failed.run, failed.result), output)
            return null
        }
        transactionTemplate.executeWithoutResult { taskAttemptRepository.saveChecks(claimed.attempt.id, passed) }
        return Verification(noChange?.conclude(passed, failure = null))
    }

    // 실패한 검증이 남긴 것을 다음 agent가 앞에서 고친 것으로 알지 않게 한다. 치우지 못해도 무엇이 실패했는지는 남긴다.
    private fun discardLeftovers(task: Task, editedFiles: List<String>) {
        try {
            workspaceManager.discardChangesExcept(task, editedFiles)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("실패한 검증이 남긴 파일을 치우지 못했다: task={}", task.id.value, e)
        }
    }

    // 라이브러리를 받지 못해 실패했으면 DownloadUnavailableException이다. 고친 코드가 잘못됐는지는 아직 모른다.
    private fun runOnce(claimed: ClaimedTask, repository: TargetRepository, run: CheckRun): CheckResult? {
        val task: Task = claimed.task
        val result: CheckResult? = checkRunner.run(claimed.attempt, workspaceManager.get(task), repository.runtime, run, claimed.cancel)
        log.info("검증: task={} {}에서 {} -> {}", task.id.value, run.directory, run.command, outcome(result))
        if (result?.passed == false && !claimed.cancel.isReceived && CheckOutput(result.output).isDownloadFailure) {
            throw DownloadUnavailableException(describe("검증에 쓸 라이브러리를 받지 못했습니다. 다시 맡기면 검증부터 합니다.", run, result))
        }
        return result
    }

    private fun outcome(result: CheckResult?): String = when {
        result == null -> "폴더가 없어 실행하지 않음"
        result.passed -> "통과"
        else -> result.reason.orEmpty()
    }

    private fun describe(message: String, run: CheckRun, failed: CheckResult): String =
        "$message ${run.directory}에서 ${run.command.take(MAX_COMMAND_LENGTH)}: ${failed.reason}\n${CheckOutput(failed.output).summary(MAX_OUTPUT_LENGTH)}"

    private class FailedCheck(val run: CheckRun, val result: CheckResult)

    companion object {
        // 작업의 실패 이유는 1000자까지 저장한다. 명령과 이유를 적을 자리를 남긴다.
        private const val MAX_OUTPUT_LENGTH = 700
        private const val MAX_COMMAND_LENGTH = 150
        private const val MAX_REASON_LENGTH = 1000
        private const val MAX_FILES = 20

        // 다음 agent에게는 원인을 찾을 만큼 넘긴다.
        private const val MAX_AGENT_OUTPUT_LENGTH = 10_000
    }
}

// 검증을 마쳐 내보내도 되는 결과.
class Verification(
    // agent가 아무것도 바꾸지 않았으면, 바꿀 것이 없다는 말을 어디까지 확인했는지. PR을 고치는 일이면 없다.
    val noChange: NoChange?,
)
