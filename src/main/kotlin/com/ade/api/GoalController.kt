package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.GetGoal
import com.ade.application.GetGoals
import com.ade.application.ReviseGoal
import com.ade.application.StartGoal
import com.ade.application.StopGoal
import com.ade.domain.GitHubSite
import com.ade.domain.GoalFinding
import com.ade.domain.GoalId
import com.ade.domain.GoalInstruction
import com.ade.domain.GoalIssueView
import com.ade.domain.GoalRoundView
import com.ade.domain.GoalSubmission
import com.ade.domain.GoalView
import com.ade.domain.Inquiry
import com.ade.domain.InvalidGoalException
import com.ade.domain.ProjectId
import com.ade.domain.Viewer
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

// 지시 하나를 적어 끝까지 맡기는 API.
@RestController
@ConditionalOnAppMode
class GoalController(
    private val startGoal: StartGoal,
    private val getGoals: GetGoals,
    private val getGoal: GetGoal,
    private val stopGoal: StopGoal,
    private val reviseGoal: ReviseGoal,
    private val gitHubSite: GitHubSite,
) {
    // 새로 시작했으면 201, 같은 key로 이미 시작했으면 200이다.
    @PostMapping("/api/v1/projects/{id}/goals")
    fun start(viewer: Viewer, @PathVariable id: String, @RequestHeader(name = "Idempotency-Key", required = false) key: String?, @RequestBody request: GoalBody): ResponseEntity<GoalResponse> {
        val project = ProjectId(id)
        val submission: GoalSubmission = startGoal.execute(viewer, project, ProjectWorkController.readKey(key), request.instruction ?: throw InvalidGoalException())
        val goal: GoalId = submission.goal.id
        val body: GoalResponse = GoalResponse.from(getGoal.execute(viewer, project, goal), gitHubSite)
        return if (submission.created) ResponseEntity.status(HttpStatus.CREATED).location(URI("/api/v1/projects/$id/goals/${goal.value}")).body(body) else ResponseEntity.ok(body)
    }

    // 새 것부터다.
    @GetMapping("/api/v1/projects/{id}/goals")
    fun list(viewer: Viewer, @PathVariable id: String): List<GoalResponse> = getGoals.execute(viewer, ProjectId(id)).map { GoalResponse.from(it, gitHubSite) }

    @GetMapping("/api/v1/projects/{id}/goals/{goalId}")
    fun get(viewer: Viewer, @PathVariable id: String, @PathVariable goalId: String): GoalResponse = GoalResponse.from(getGoal.execute(viewer, ProjectId(id), GoalId(goalId)), gitHubSite)

    // 진행 중인 목표에 지시를 더한다. 앞의 지시와 어긋나면 나중 것을 따른다. 아직 반영하지 않은 마지막 지시와 같은 글이면 더하지 않는다.
    @PostMapping("/api/v1/projects/{id}/goals/{goalId}/instructions")
    fun revise(viewer: Viewer, @PathVariable id: String, @PathVariable goalId: String, @RequestBody request: GoalBody): GoalResponse =
        GoalResponse.from(reviseGoal.execute(viewer, ProjectId(id), GoalId(goalId), request.instruction ?: throw InvalidGoalException()), gitHubSite)

    // 기다리거나 실행 중인 작업도 취소한다. 이미 연 PR은 그대로 둔다. 이미 멈췄으면 그대로다.
    @PostMapping("/api/v1/projects/{id}/goals/{goalId}/cancel")
    fun cancel(viewer: Viewer, @PathVariable id: String, @PathVariable goalId: String): GoalResponse = GoalResponse.from(stopGoal.execute(viewer, ProjectId(id), GoalId(goalId)), gitHubSite)
}

class GoalBody(
    val instruction: String?,
)

class GoalResponse(
    val id: String,
    val instruction: String,
    // 도중에 더한 지시. 더한 차례다.
    val addedInstructions: List<GoalInstructionResponse>,
    // ACTIVE, ASKING, LIMITED, DONE, STOPPED
    val status: String,
    // 지금 왜 나아가지 못하는지.
    val note: String?,
    val round: Int,
    val maxRounds: Int,
    // 추정 비용.
    val spentUsd: BigDecimal,
    val budgetUsd: BigDecimal,
    val maxIssues: Int,
    // 이 지시의 GitHub 이슈. 아직 만들지 않았으면 null이다.
    val issueUrl: String?,
    // 서버가 PR을 스스로 병합하는지. 아니면 사람이 병합해야 나아간다.
    val merges: Boolean,
    // 물은 차례다. 답을 기다리는 것은 status가 OPEN이고, /inquiries/{id}/answer로 답한다.
    val questions: List<GoalQuestionResponse>,
    val results: GoalResultsResponse,
    val requirements: List<GoalRequirementResponse>,
    val rounds: List<GoalRoundResponse>,
    val issues: List<GoalIssueResponse>,
    val createdAt: Instant,
    val endedAt: Instant?,
) {
    companion object {
        fun from(view: GoalView, site: GitHubSite): GoalResponse = with(view.goal) {
            val repository: String = view.project.repository.name
            // 요구 사항을 본 마지막 바퀴의 것이다.
            val findings: Map<Int, GoalFinding> = view.rounds.lastOrNull { it.round.findings.isNotEmpty() }?.round?.findings.orEmpty().associateBy { it.requirement }
            GoalResponse(
                id.value, instruction, view.instructions.map { GoalInstructionResponse.from(it) }, status.name, note, round, limits.rounds, view.spentUsd.setScale(2, RoundingMode.HALF_UP), limits.budgetUsd.setScale(2, RoundingMode.HALF_UP), limits.issues,
                issue.number?.let { site.issue(repository, it) }, view.willMerge, view.questions.map { GoalQuestionResponse.from(it) }, GoalResultsResponse.from(view),
                requirements.mapIndexed { index, text -> GoalRequirementResponse(text, findings[index + 1]?.isMet, findings[index + 1]?.evidence.orEmpty()) },
                view.rounds.map { GoalRoundResponse.from(it) }, view.issues.map { GoalIssueResponse.from(it, repository, site) }, createdAt, endedAt,
            )
        }
    }
}

class GoalInstructionResponse(
    val text: String,
    // 더한 사람의 GitHub 이름.
    val addedBy: String,
    val addedAt: Instant,
    // 이것을 반영해 나눈 회차. 아직 반영하지 않았으면 null이다.
    val round: Int?,
) {
    companion object {
        fun from(instruction: GoalInstruction) = with(instruction) { GoalInstructionResponse(text, by, createdAt, round) }
    }
}

class GoalQuestionResponse(
    val id: Long,
    val question: String,
    // 왜 물었는지.
    val background: String?,
    val options: List<String>,
    // OPEN, ANSWERED, WITHDRAWN
    val status: String,
    val answer: String?,
    val askedAt: Instant,
    val answeredAt: Instant?,
) {
    companion object {
        fun from(inquiry: Inquiry) = with(inquiry) { GoalQuestionResponse(id.value, content.question, content.background, content.options, status.name, answer?.text, askedAt, answer?.answeredAt) }
    }
}

// 나중에 견줄 수 있게 센 것. 걸린 시간은 createdAt과 endedAt, 비용은 spentUsd다.
class GoalResultsResponse(
    val issues: Int,
    val merged: Int,
    val mergedByServer: Int,
    // 사람이 끼어든 횟수. 답한 질문, 직접 병합한 PR, PR의 댓글로 시킨 것이다.
    val answers: Int,
    val mergedByPerson: Int,
    val requests: Int,
    // 실패하거나 끊긴 agent 실행.
    val failedAttempts: Int,
) {
    companion object {
        fun from(view: GoalView) = with(view.results) { GoalResultsResponse(issues, merged, mergedByServer, answers, merged - mergedByServer, requests, failedAttempts) }
    }
}

class GoalRequirementResponse(
    val text: String,
    // 아직 보지 않았으면 null이다.
    val isMet: Boolean?,
    // agent가 적은 근거.
    val evidence: List<String>,
)

class GoalRoundResponse(
    val number: Int,
    // ISSUES, DONE, QUESTION. 아직 나누는 중이거나 실패했으면 null이다.
    val outcome: String?,
    val summary: String?,
    val taskId: String,
    val taskStatus: String,
    val link: String,
) {
    companion object {
        fun from(view: GoalRoundView) = with(view.plan.task) { GoalRoundResponse(view.round.number, view.round.outcome?.name, view.round.summary, id.value, status.name, "/ui/tasks/${id.value}") }
    }
}

class GoalIssueResponse(
    val number: Int,
    val round: Int,
    val title: String,
    // 먼저 끝나야 할 이슈의 number. 없으면 비어 있다.
    val after: List<Int>,
    // TODO, RUNNING, DONE, RETRY, PERSON, STOPPED, FAILED, BLOCKED, WITHDRAWN
    val state: String,
    val reason: String?,
    val issueUrl: String?,
    val prUrl: String?,
    // 아직 맡기지 않았으면 null이다.
    val taskId: String?,
    val link: String?,
) {
    companion object {
        fun from(view: GoalIssueView, repository: String, site: GitHubSite) = with(view.progress) {
            GoalIssueResponse(
                issue.number, issue.round, issue.title, issue.after, state.name, reason, issue.issue.number?.let { site.issue(repository, it) },
                task?.prUrl, task?.id?.value, task?.let { "/ui/tasks/${it.id.value}" },
            )
        }
    }
}
