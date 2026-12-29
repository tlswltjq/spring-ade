package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.AnalysisRepository
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GoalRepository
import com.ade.storage.ProjectWorkRepository
import com.ade.storage.SubmissionKeyRepository
import com.ade.storage.TaskRepository
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import org.springframework.stereotype.Component

// 화면과 API에서 프로젝트에 맡긴 일을 접수한다. 같은 key로 다시 온 요청이면 새로 접수하지 않고 앞의 결과를 돌려준다. 내용이 다르면 SubmissionKeyReusedException이다.
// 진행 중인 일이 이미 있는지는 이것과 상관없이 TaskSubmitter와 AnalysisSubmitter가 본다. 이슈의 댓글과 버튼이 겹쳐도 하나만 생긴다.
@Component
@ConditionalOnAppMode
class ProjectWorkSubmitter(
    private val projectCatalog: ProjectCatalog,
    private val agentReader: AgentReader,
    private val taskSubmitter: TaskSubmitter,
    private val workOverlaps: WorkOverlaps,
    private val taskSequencer: TaskSequencer,
    private val analysisSubmitter: AnalysisSubmitter,
    private val goalStarter: GoalStarter,
    private val goalRepository: GoalRepository,
    private val issueRegistrar: IssueRegistrar,
    private val filedIssueRepository: FiledIssueRepository,
    private val taskRepository: TaskRepository,
    private val analysisRepository: AnalysisRepository,
    private val submissionKeyRepository: SubmissionKeyRepository,
    private val projectWorkRepository: ProjectWorkRepository,
    private val clock: Clock,
) {
    fun submitTask(project: Project, key: SubmissionKey, request: ProjectTaskRequest): Submission = once(
        project, SubmissionAction.TASK, key,
        // 본 것(acknowledged)은 맡길 내용이 아니라 넣지 않는다. 본 것이 달라도 같은 요청이다.
        payload = listOf(request.issueNumber.toString(), request.scope, request.instruction, request.agent) + priorsOf(request),
        load = { Submission(checkNotNull(taskRepository.find(TaskId(it))), created = false) },
        submit = { record ->
            val repository: TargetRepository = findReady(project)
            if (request.after.any { !projectWorkRepository.hasTask(project.id, it) }) throw PriorTaskRejectedException()
            val agent: String = agentReader.resolveName(repository, request.agent ?: repository.agent)
            val order = TaskOrder(repository, request.issueNumber, request.scope, request.instruction, agent, request.after)
            taskSubmitter.submit(order, onCreated = { workOverlaps.requireSeen(it, request.acknowledged) }, after = { task ->
                // 이슈의 댓글로 맡길 때와 같다(IssueRequestSubmitter). 이미 연 PR을 고치는 중이면 새로 시킨 것은 하지 않으므로 잇지 않고, 멈춘 작업을 기다리던 작업은 이것을 기다리게 한다.
                if (task.fixNumber > 0) throw FixInProgressException()
                record(task.id.value)
                taskSequencer.follow(task) ?: throw PriorTaskUnclearException(PriorTaskProblem.CIRCULAR)
            })
        },
    )

    // agent를 적지 않으면 프로젝트의 설정에 적은 것, 그것도 없으면 서버의 기본 분석 에이전트다.
    fun submitAnalysis(project: Project, key: SubmissionKey, issueNumber: Int, agent: String?): AnalysisSubmission = once(
        project, SubmissionAction.ANALYSIS, key,
        payload = listOf(issueNumber.toString(), agent),
        load = { AnalysisSubmission(checkNotNull(analysisRepository.findRecord(AnalysisId(it))).analysis, created = false) },
        submit = { record ->
            val repository: TargetRepository = findReady(project)
            val name: String = agent ?: repository.analyst ?: agentReader.defaults.analysis ?: throw AgentNotRegisteredException()
            analysisSubmitter.submit(repository, issueNumber, agentReader.readForAnalysis(name).profile.name, after = { record(it.analysis.id.value) })
        },
    )

    fun submitGoal(viewer: Viewer, project: Project, key: SubmissionKey, instruction: String): GoalSubmission = once(
        project, SubmissionAction.GOAL, key,
        payload = listOf(instruction),
        load = { GoalSubmission(checkNotNull(goalRepository.find(GoalId(it))), created = false) },
        submit = { record -> GoalSubmission(goalStarter.start(viewer, project, findReady(project), instruction, after = { record(it.id.value) }), created = true) },
    )

    // 적어 두기만 한다. GitHub에 만드는 것은 IssueFiler가 한다.
    fun submitIssue(viewer: Viewer, project: Project, key: SubmissionKey, title: String, body: String): IssueFiling = once(
        project, SubmissionAction.ISSUE, key,
        payload = listOf(title, body),
        load = { IssueFiling(checkNotNull(filedIssueRepository.find(it)), created = false) },
        submit = { record -> IssueFiling(issueRegistrar.register(viewer, project, title, body, after = { record(it.id) }), created = true) },
    )

    private fun findReady(project: Project): TargetRepository {
        if (project.state != ProjectState.READY) throw ProjectStateException(project.state)
        return projectCatalog.getReady(project.ref)
    }

    // submit은 접수와 한 트랜잭션에서 record를 부른다. key를 적지 못하면 접수도 되돌린다.
    private fun <T> once(project: Project, action: SubmissionAction, key: SubmissionKey, payload: List<String?>, load: (String) -> T, submit: (record: (String) -> Unit) -> T): T {
        val hash: String = hash(payload)
        // 그 뒤에 프로젝트를 멈췄어도 앞의 결과를 돌려준다. 상태를 확인하기 전에 본다.
        findResult(project, action, key, hash)?.let { return load(it) }
        return try {
            submit { resultId ->
                // 확인한 뒤에 멈추거나 막혔을 수 있다. 상태를 바꾸는 쪽은 이 트랜잭션이 끝나기를 기다린다.
                val state: ProjectState = projectWorkRepository.shareState(project.id)
                if (state != ProjectState.READY) throw ProjectStateException(state)
                if (!submissionKeyRepository.append(project.id, action, key, hash, resultId, Instant.now(clock))) throw KeyTakenException()
            }
        } catch (_: KeyTakenException) {
            // 같은 key의 요청이 함께 와서 먼저 접수했다.
            load(checkNotNull(findResult(project, action, key, hash)))
        }
    }

    private fun findResult(project: Project, action: SubmissionAction, key: SubmissionKey, hash: String): String? {
        val submitted: SubmittedRequest = submissionKeyRepository.find(project.id, action, key) ?: return null
        if (submitted.payloadHash != hash) throw SubmissionKeyReusedException()
        return submitted.resultId
    }

    // 적은 차례는 뜻이 없다. 하나도 없거나 하나면 하나만 적을 수 있던 때와 같은 값이라, 그때 보낸 요청을 다시 보내도 같은 요청으로 본다.
    private fun priorsOf(request: ProjectTaskRequest): List<String?> = request.after.map { it.value }.distinct().sorted().ifEmpty { listOf(null) }

    // 길이를 함께 적어, 값을 다르게 나눈 두 본문이 같아지지 않게 한다. 적지 않은 것과 빈 글도 다르다.
    private fun hash(payload: List<String?>): String {
        val text: String = payload.joinToString("") { if (it == null) "-;" else "${it.length}:$it;" }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
    }

    private class KeyTakenException : RuntimeException()
}

// 맡길 작업. 값의 모양은 부르는 쪽이 확인한다.
class ProjectTaskRequest(
    val issueNumber: Int,
    val scope: String?,
    val instruction: String?,
    val agent: String?,
    // 먼저 끝나야 할 작업들. 모두 같은 프로젝트의 것이어야 한다. 없으면 비어 있다.
    val after: List<TaskId>,
    // 이 이슈에 이미 맡긴 일 가운데 사람이 보고도 맡기겠다고 한 것(WorkOverlap.mark). 겹치는 것이 여기에 없으면 WorkOverlapException이다.
    val acknowledged: Set<String> = emptySet(),
)

// 요청마다 보내는 쪽이 정하는 값. 같은 요청을 다시 보낼 때는 같은 값을 쓴다(Idempotency-Key).
@JvmInline
value class SubmissionKey(val value: String) {
    companion object {
        // 길이는 table의 column에 맞춘다. 올바르지 않으면 null이다.
        fun of(value: String?): SubmissionKey? = value?.takeIf { KEY.matches(it) }?.let { SubmissionKey(it) }

        private val KEY = Regex("[!-~]{1,100}")
    }
}

enum class SubmissionAction { TASK, ANALYSIS, GOAL, ISSUE }

// 전에 접수한 요청.
class SubmittedRequest(
    val payloadHash: String,
    // 만들었거나 이은 작업이나 분석의 id.
    val resultId: String,
)

// 같은 key로 다른 내용을 보냈다. 새 내용을 조용히 버리지 않으려고 거절한다.
class SubmissionKeyReusedException : RuntimeException()
