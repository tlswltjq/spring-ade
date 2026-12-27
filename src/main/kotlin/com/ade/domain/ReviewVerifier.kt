package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskAttemptRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 병합 전 리뷰에 넘길 테스트 결과를 마련한다. 리뷰어에게는 테스트를 실행할 권한을 주지 않는다. PR의 코드가 리뷰어와 같은 container에서 돌면 리뷰어의 답을 바꿀 수 있다.
// 대신 서버가 PR의 마지막 commit을 따로 띄운 container에서 검증한다. 거기에는 token이 없고, 리뷰어를 띄우기 전에 지운다.
@Component
@ConditionalOnWorker
class ReviewVerifier(
    private val pullRequests: PullRequests,
    private val pullRequestRepository: PullRequestRepository,
    private val taskReader: TaskReader,
    private val taskChecks: TaskChecks,
    private val workspaceManager: WorkspaceManager,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 리뷰할 작업 공간과 실행 환경을 준비한 뒤에 부른다. 끝나면 작업 공간은 PR의 commit 그대로다.
    // 하나라도 통과하지 못하면 TaskPreparationException이다. AI에 묻지 않고 사람에게 넘긴다. 취소를 받으면 하던 것을 멈추고 돌아온다.
    fun verify(claimed: ClaimedTask, repository: TargetRepository, headCommit: String): ReviewChecks {
        val changedFiles: List<String> = readChangedFiles(claimed.task)
        val runs: List<CheckRun> = repository.checkRunsFor(changedFiles)
        val passed: List<CheckRecord> = findPassed(claimed.task, headCommit)
        val done: MutableList<CheckRecord> = mutableListOf()
        val records: MutableList<CheckRecord> = mutableListOf()
        for (run: CheckRun in runs) {
            if (claimed.cancel.isReceived) break
            val earlier: CheckRecord? = passed.find { it.directory == run.directory && it.command == run.command }
            if (earlier == null) {
                val result: CheckResult? = runOnce(claimed, repository, run)
                if (claimed.cancel.isReceived) break
                if (result?.passed == false) {
                    save(claimed, changedFiles, done + CheckRecord(run.directory, run.command, CheckOutcome.FAILED, result.reason))
                    throw TaskPreparationException(TaskChecks.describe("병합할 커밋이 검증을 통과하지 못했습니다.", run, result))
                }
                done += TaskChecks.recordOf(run, result)
            }
            records += earlier ?: done.last()
        }
        if (done.isNotEmpty()) {
            save(claimed, changedFiles, done)
            cleanUp(claimed.task)
        }
        return ReviewChecks(records, if (runs.isEmpty()) CheckSkip.of(repository, changedFiles) else null)
    }

    // 이름을 바꿨으면 전의 폴더도 바뀐 것이다.
    private fun readChangedFiles(task: Task): List<String> =
        pullRequests.findFiles(task.repository, checkNotNull(pullRequestRepository.find(task.id)).number).flatMap { listOfNotNull(it.path, it.previousPath) }.distinct()

    // 이 commit을 push하기 전에 통과한 것. 기준 branch를 합쳤으면 commit이 달라 하나도 없다.
    private fun findPassed(task: Task, headCommit: String): List<CheckRecord> =
        taskReader.readHistory(task.id).attempts.lastOrNull { it.pushedCommit == headCommit }?.verification?.checks.orEmpty().filter { it.outcome == CheckOutcome.PASSED }

    private fun runOnce(claimed: ClaimedTask, repository: TargetRepository, run: CheckRun): CheckResult? = try {
        taskChecks.run(claimed, repository, run)
    } catch (e: DownloadUnavailableException) {
        if (claimed.cancel.isReceived) null else throw TaskPreparationException(e.message.orEmpty())
    }

    // 이 시도에서 실행한 것만 적는다. 앞에서 통과한 것은 그것을 실행한 시도에 있다.
    private fun save(claimed: ClaimedTask, changedFiles: List<String>, checks: List<CheckRecord>) = transactionTemplate.executeWithoutResult {
        taskAttemptRepository.saveVerification(claimed.attempt.id, Verification(Instant.now(clock), changedFiles.size, skip = null, checks))
    }

    // 검증이 만들거나 고친 파일을 리뷰어가 PR의 것으로 읽지 않게 한다. 치우지 못했으면 리뷰하지 않는다.
    private fun cleanUp(task: Task) {
        try {
            workspaceManager.discardChangesExcept(task, emptyList())
            workspaceManager.removeIgnoredFiles(task)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            throw TaskPreparationException("검증이 남긴 파일을 치우지 못해 리뷰하지 않았습니다.", e.message.orEmpty(), e)
        }
    }
}

// 리뷰할 commit에서 서버가 실행한 검증. 모두 통과했거나 폴더가 없어 실행하지 않은 것이다.
class ReviewChecks(
    val records: List<CheckRecord>,
    // 실행할 것이 하나도 없었으면 그 이유.
    val skip: CheckSkip?,
)
