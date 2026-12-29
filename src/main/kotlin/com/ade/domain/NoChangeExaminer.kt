package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.TaskAttemptRepository
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper

// 이슈를 맡은 agent가 아무것도 바꾸지 않았을 때, 바꿀 것이 없다는 말을 어디까지 믿을지 정한다. 검증을 실행하는 것은 ChangeVerifier다.
@Component
@ConditionalOnWorker
class NoChangeExaminer(
    private val workspaceManager: WorkspaceManager,
    private val snapshots: RepositorySnapshots,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskReader: TaskReader,
    private val jsonMapper: JsonMapper,
    private val transactionTemplate: TransactionTemplate,
) {
    // 바꾼 것이 있거나 PR을 고치는 일이면 null이다. 응답은 DB에서 읽어, 서버가 멈췄다 켜져도 같은 답이 나온다.
    fun examine(claimed: ClaimedTask, changedFiles: List<String>): NoChangeCase? {
        val task: Task = claimed.task
        if (task.fixNumber > 0) return null
        val attempt: AttemptRecord = taskReader.readHistory(task.id).attempts.last()
        if (attempt.foundNoChanges) {
            // 앞에서 검증하다가 멈췄다. 남은 파일은 검증이 만든 것이다. 다시 하는 검증에 섞이지 않게 치운다.
            if (changedFiles.isNotEmpty()) workspaceManager.discardChangesExcept(task, emptyList())
        } else if (changedFiles.isNotEmpty()) {
            return null
        }
        val said: AgentNoChange = AgentNoChange.read(attempt.finalResponse, jsonMapper)
            ?: return NoChangeCase.settled(NoChangeResult.UNCONFIRMED, "에이전트가 변경할 내용이 없는 이유를 정해진 형식으로 작성하지 않았거나 서로 다르게 작성했습니다. 마지막 응답을 직접 확인해 주세요.")
        return when (said.claim) {
            AgentNoChange.Claim.EXPLAINED -> NoChangeCase.settled(NoChangeResult.EXPLAINED, "답변은 마지막 응답에서 확인할 수 있습니다.", said.reason, findReal(task, said.evidence).map { it.first })
            AgentNoChange.Claim.UNSURE -> NoChangeCase.settled(NoChangeResult.UNCONFIRMED, "에이전트도 확실하지 않다고 답했습니다.", said.reason, findReal(task, said.evidence).map { it.first })
            AgentNoChange.Claim.ALREADY_DONE -> {
                val real: List<Pair<String, String>> = findReal(task, said.evidence)
                val fake: List<String> = said.evidence - real.map { it.first }.toSet()
                when {
                    said.evidence.isEmpty() -> NoChangeCase.settled(NoChangeResult.UNCONFIRMED, "에이전트가 이미 구현되어 있다고 판단했지만 근거로 제시한 파일이 없습니다.", said.reason)
                    real.isEmpty() -> NoChangeCase.settled(NoChangeResult.UNCONFIRMED, "에이전트가 근거로 제시한 파일이 저장소에 없습니다: ${fake.joinToString("; ")}", said.reason)
                    else -> NoChangeCase(settled = null, files = real.map { it.second }.distinct(), real.map { it.first }, said.reason, fake)
                }
            }
        }
    }

    // 검증을 시작하기 앞에서 부른다. 검증이 만든 파일이 남은 채로 서버가 멈춰도 agent가 바꾼 것으로 알지 않는다.
    fun mark(id: AttemptId) = transactionTemplate.executeWithoutResult { taskAttemptRepository.markNoChanges(id) }

    // 근거와 그 파일의 경로. 시작한 commit에 있는 것만이다.
    private fun findReal(task: Task, evidence: List<String>): List<Pair<String, String>> {
        if (evidence.isEmpty()) return emptyList()
        val snapshot = RepositorySnapshot(task.repository, workspaceManager.startCommit(task))
        return evidence.mapNotNull { text -> snapshots.findEvidence(snapshot, text)?.let { text to it.path } }
    }
}

// 바꾼 것 없이 끝낸 일 하나.
class NoChangeCase(
    // 검증해 볼 것이 없어 이미 정해졌으면 그 결과. 없으면 files에 맞는 검증을 실행해 보고 정한다.
    private val settled: NoChange?,
    // 근거로 든 파일의 경로.
    val files: List<String>,
    private val evidence: List<String>,
    private val reason: String?,
    // 근거로 들었지만 저장소에 없는 것.
    private val fake: List<String>,
) {
    // failure는 통과하지 못한 검증이다. 검증이 실패한 것은 작업의 실패가 아니다. 바꾼 것이 없으므로 agent에게 고치라고 하지도 않는다.
    fun conclude(passed: List<CheckRecord>, failure: String?): NoChange = settled ?: when {
        failure != null -> of(NoChangeResult.UNCONFIRMED, "에이전트가 이미 구현되어 있다고 판단했지만, 근거로 제시한 파일의 검증이 실패했습니다. $failure")
        passed.any { !CheckCommands.runsNoCode(it.command) } -> of(NoChangeResult.CONFIRMED, "통과한 검증: ${passed.joinToString("; ") { "${it.directory}에서 ${it.command}" }}")
        // 하나라도 지어냈으면 나머지 말도 그대로 믿지 않는다.
        fake.isNotEmpty() -> of(NoChangeResult.UNCONFIRMED, "에이전트가 근거로 제시한 파일 중 저장소에 없는 것이 있고, 코드를 실행해 통과한 검증도 없습니다.")
        passed.isEmpty() -> of(NoChangeResult.UNCHECKED, "근거로 제시한 파일에 맞는 검증 명령이 프로젝트 설정에 없습니다.")
        else -> of(NoChangeResult.UNCHECKED, "근거로 제시한 파일의 검증 명령은 파일이 있는지만 확인합니다. 코드를 실행해 검증하지는 않았습니다.")
    }

    private fun of(result: NoChangeResult, note: String): NoChange =
        NoChange(result, (if (fake.isEmpty()) note else "$note\n저장소에 없는 근거는 제외했습니다: ${fake.joinToString("; ")}").take(MAX_NOTE_LENGTH).dropLastWhile { it.isHighSurrogate() }, reason, evidence)

    companion object {
        // column에 넣을 수 있는 만큼보다 작다. 검증이 아주 많은 저장소일 수 있다.
        private const val MAX_NOTE_LENGTH = 10_000

        fun settled(result: NoChangeResult, note: String, reason: String? = null, evidence: List<String> = emptyList()): NoChangeCase =
            NoChangeCase(NoChange(result, note, reason, evidence), files = emptyList(), evidence, reason, fake = emptyList())
    }
}
