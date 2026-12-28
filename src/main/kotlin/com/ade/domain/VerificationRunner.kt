package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

// 꺼낸 확인 하나를 실행한다. 기준 branch의 최신 commit을 새로 꺼내, 설정에 적은 검증을 모든 폴더에서 실행한다. 작업의 검증(ChangeVerifier)과 같은 container를 쓴다.
// agent를 실행하지 않고, 저장소에 아무것도 쓰지 않는다. container에는 token을 넣지 않는다.
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class VerificationRunner(
    private val verificationWorkspaces: VerificationWorkspaces,
    private val agentContainers: AgentContainers,
    private val checkRunner: CheckRunner,
    private val checkProgressRecorder: CheckProgressRecorder,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // 취소를 받아 멈췄으면 null이다. 서버가 멈추는 중이면 InterruptedException이다.
    fun run(claimed: ClaimedVerification): VerificationResult? {
        val repository: RepositoryRef = claimed.project.ref
        var baseCommit: String? = null
        val result: VerificationResult = try {
            val prepared: VerificationWorkspace = verificationWorkspaces.prepare(claimed.id, repository, claimed.revision.settings.baseBranch)
            baseCommit = prepared.baseCommit
            prepareEnvironment(claimed)
            runChecks(claimed, prepared)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("설정을 확인하지 못했다: verification={}", claimed.id.value, e)
            VerificationResult(passed = false, baseCommit, imageDigest = null, reasonOf(e))
        } finally {
            checkProgressRecorder.clear(claimed)
            clean(claimed.id, repository)
        }
        return if (claimed.cancel.isReceived) null else result
    }

    private fun prepareEnvironment(claimed: ClaimedVerification) {
        try {
            agentContainers.prepare(claimed.revision.runtime, claimed.cancel)
        } catch (e: IllegalStateException) {
            throw TaskPreparationException("실행 환경을 준비하지 못했습니다. 고른 환경의 image가 서버에 있는지, Docker가 돌고 있는지 확인해 주세요.", e.message.orEmpty(), e)
        }
    }

    private fun runChecks(claimed: ClaimedVerification, prepared: VerificationWorkspace): VerificationResult {
        var imageDigest: String? = null
        val runs: List<CheckRun> = claimed.revision.settings.checks.flatMap { it.allRuns() }
        for ((index: Int, run: CheckRun) in runs.withIndex()) {
            if (claimed.cancel.isReceived) break
            checkProgressRecorder.start(claimed, runs, index)
            val result: CheckResult? = checkRunner.run(claimed, prepared.workspace, claimed.revision.runtime, run, claimed.cancel)
            imageDigest = result?.image?.substringAfterLast('@') ?: imageDigest
            log.info("설정 확인: verification={} {}에서 {} -> {}", claimed.id.value, run.directory, run.command, if (result?.passed == true) "통과" else result?.reason ?: "폴더 없음")
            if (result?.passed != true) return VerificationResult(passed = false, prepared.baseCommit, imageDigest, describe(run, result))
        }
        return VerificationResult(passed = true, prepared.baseCommit, imageDigest)
    }

    // 출력의 인증 정보는 CheckRunner가 가렸다.
    private fun describe(run: CheckRun, result: CheckResult?): String {
        if (result == null) return "기준 브랜치에 ${run.directory} 폴더가 없거나 비어 있습니다."
        val output = CheckOutput(result.output)
        val title: String = if (output.isDownloadFailure) "검증에 쓸 라이브러리를 받지 못했습니다. 잠시 뒤에 다시 확인해 주세요." else "검증에 실패했습니다."
        return "$title ${run.directory}에서 ${run.command.take(MAX_COMMAND_LENGTH)}: ${result.reason}\n${output.summary(MAX_OUTPUT_LENGTH)}"
    }

    private fun reasonOf(e: Exception): String = (e as? TaskPreparationException)?.reason ?: "확인을 실행하지 못했습니다. 이유는 서버의 로그에 있습니다."

    // 지우지 못해도 결과는 바뀌지 않는다. 다음 확인이 지운다.
    private fun clean(id: VerificationId, repository: RepositoryRef) {
        try {
            verificationWorkspaces.remove(id, repository)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("확인에 쓴 작업 공간을 지우지 못했다: verification={}", id.value, e)
        }
    }

    companion object {
        private const val MAX_COMMAND_LENGTH = 300
        private const val MAX_OUTPUT_LENGTH = 4000
    }
}
