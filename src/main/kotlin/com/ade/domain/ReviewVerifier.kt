package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskAttemptRepository
import java.time.Clock
import java.time.Instant
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 병합 전 리뷰에 넘길 테스트 결과를 마련한다. 리뷰어에게는 테스트를 실행할 권한을 주지 않는다. PR의 코드가 리뷰어와 같은 container에서 돌면 리뷰어의 답을 바꿀 수 있다.
// 대신 서버가 PR의 마지막 commit을 따로 띄운 container에서 검증한다. 거기에는 token이 없고, 리뷰어를 띄우기 전에 지운다.
@Component
@ConditionalOnWorker
class ReviewVerifier(
    private val pullRequests: PullRequests,
    private val fixGuard: FixGuard,
    private val pullRequestRepository: PullRequestRepository,
    private val taskChecks: TaskChecks,
    private val checkProgressRecorder: CheckProgressRecorder,
    private val workspaceManager: WorkspaceManager,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val outageWaiter: OutageWaiter,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 리뷰할 작업 공간과 실행 환경을 준비한 뒤에 부른다. 끝나면 작업 공간은 PR의 commit 그대로다.
    // push하기 전에 통과한 것도 다시 한다. push한 commit에는 그 검증이 바꾼 파일까지 들어 있어, 그대로 통과한다고 할 수 없다.
    // 하나라도 통과하지 못하면 TaskPreparationException이다. AI에 묻지 않고 리뷰를 끝낸다. 취소를 받으면 하던 것을 멈추고 돌아온다.
    // 검증하는 사이에 PR이 끝났거나 마지막 commit이 바뀌었으면 FixDroppedException이다.
    fun verify(claimed: ClaimedTask, repository: TargetRepository, fix: TaskFix): ReviewChecks {
        val changedFiles: List<String> = readChangedFiles(claimed.task)
        val runs: List<CheckRun> = repository.checkRunsFor(changedFiles)
        if (runs.isEmpty()) {
            val skip: CheckSkip = CheckSkip.of(repository, changedFiles)
            save(claimed, Verification(Instant.now(clock), changedFiles.size, skip, emptyList()))
            return ReviewChecks(emptyList(), skip)
        }

        val done: MutableList<ReviewCheck> = mutableListOf()
        try {
            runAll(claimed, repository, runs, done)
        } catch (e: Exception) {
            // 서버가 멈추는 중이면 저장하지 않는다. 다시 켜면 처음부터 한다.
            rethrowIfInterrupted(e)
            saveAfterFailure(claimed, recordOf(changedFiles, runs, done), e)
            throw if (e is DownloadUnavailableException) TaskPreparationException(e.message.orEmpty(), cause = e) else e
        } finally {
            checkProgressRecorder.clear(claimed.attempt)
        }
        save(claimed, recordOf(changedFiles, runs, done))
        if (!claimed.cancel.isReceived) startOver(claimed, fix)
        return ReviewChecks(done, skip = null)
    }

    // 밖에서 연 PR이면 실행하지 않고, 하지 않았다는 것만 적는다. 저장소에 쓸 수 있는 사람이 올렸어도 서버의 컴퓨터까지 맡긴 것은 아니다. 테스트는 GitHub의 CI가 한다.
    fun skipOutside(claimed: ClaimedTask): ReviewChecks {
        save(claimed, Verification(Instant.now(clock), readChangedFiles(claimed.task).size, CheckSkip.OUTSIDE, emptyList()))
        return ReviewChecks(emptyList(), CheckSkip.OUTSIDE)
    }

    // 실행한 것을 done에 더한다. 하나라도 통과하지 못했거나 취소를 받으면 멈춘다.
    private fun runAll(claimed: ClaimedTask, repository: TargetRepository, runs: List<CheckRun>, done: MutableList<ReviewCheck>) {
        for ((index: Int, run: CheckRun) in runs.withIndex()) {
            if (claimed.cancel.isReceived) return
            checkProgressRecorder.start(claimed.attempt, runs, index)
            val result: CheckResult? = try {
                taskChecks.run(claimed, repository, run, NEXT_REVIEW)
            } catch (e: DownloadUnavailableException) {
                if (claimed.cancel.isReceived) return else throw e
            }
            // 취소해 멈춘 검증은 실패한 것이 아니다.
            if (claimed.cancel.isReceived) return
            done += ReviewCheck(TaskChecks.recordOf(run, result), result?.output.orEmpty())
            if (result?.passed == false) throw TaskPreparationException(TaskChecks.describe("${FixResult.REVIEW_CHECK_FAILED} $NEXT_REVIEW", run, result))
        }
    }

    // 이름을 바꿨으면 전의 폴더도 바뀐 것이다.
    private fun readChangedFiles(task: Task): List<String> =
        pullRequests.findFiles(task.repository, checkNotNull(pullRequestRepository.find(task.id)).number).flatMap { listOfNotNull(it.path, it.previousPath) }.distinct()

    // done은 runs의 앞에서부터다. 나머지는 실행하지 않은 것으로 적는다. 빼면 모두 통과한 것으로 보인다.
    private fun recordOf(changedFiles: List<String>, runs: List<CheckRun>, done: List<ReviewCheck>) =
        Verification(Instant.now(clock), changedFiles.size, skip = null, done.map { it.record } + runs.drop(done.size).map { CheckRecord(it.directory, it.command, CheckOutcome.NOT_RUN) })

    private fun save(claimed: ClaimedTask, verification: Verification) {
        transactionTemplate.executeWithoutResult { taskAttemptRepository.saveVerification(claimed.attempt.id, verification) }
    }

    // 저장하지 못해도 사람에게는 리뷰를 끝내지 못한 이유를 알린다.
    private fun saveAfterFailure(claimed: ClaimedTask, verification: Verification, failure: Exception) {
        try {
            save(claimed, verification)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.error("리뷰 전의 검증을 저장하지 못했다: task={}", claimed.task.id.value, e)
            failure.addSuppressed(e)
        }
    }

    // 검증이 만들거나 고친 것을 리뷰어가 PR의 것으로 읽지 않게 작업 공간을 새로 만든다. 치우지 못했으면 리뷰하지 않는다.
    // 바뀐 것을 찾아 치우는 것으로는 모자란다. git은 폴더 안의 .git, submodule의 안, FIFO, 빈 폴더, 읽기 권한을 알려 주지 않는다.
    // 남은 .git의 설정에 적힌 명령은 리뷰어가 그 폴더에서 git을 부를 때 리뷰어의 container에서 돈다.
    private fun startOver(claimed: ClaimedTask, fix: TaskFix) {
        try {
            outageWaiter.run({ claimed.cancel.isReceived }) {
                fixGuard.requireOpen(claimed.task, fix)
                workspaceManager.prepare(claimed.task, fix)
            }
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            if (e is FixDroppedException || e is GitHubUnavailableException || e is TaskPreparationException) throw e
            throw TaskPreparationException("검증이 남긴 파일을 치우지 못해 리뷰하지 않았습니다.", e.message.orEmpty(), e)
        }
    }

    companion object {
        // 다시 하는 것은 AutoMergeJudge가 정한다. 작업은 실패한 것이 아니라 다시 맡길 수 없다.
        private const val NEXT_REVIEW = "두 번까지 리뷰하고, 그 뒤에는 고친 커밋이 PR에 올라오면 다시 리뷰합니다."
    }
}

// 리뷰할 commit에서 서버가 실행한 검증. 모두 통과했거나 폴더가 없어 실행하지 않은 것이다.
class ReviewChecks(
    val checks: List<ReviewCheck>,
    // 실행할 것이 하나도 없었으면 그 이유.
    val skip: CheckSkip?,
)

class ReviewCheck(
    val record: CheckRecord,
    // 검증이 찍은 글의 끝부분. 저장하지 않고 리뷰어에게만 넘긴다.
    val output: String,
)
