package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.GetProjectBoard
import com.ade.application.GetProjectIssues
import com.ade.application.SubmitProjectAnalysis
import com.ade.application.SubmitProjectTask
import com.ade.domain.AnalysisEntry
import com.ade.domain.AnalysisSubmission
import com.ade.domain.GitHubSite
import com.ade.domain.IssueWork
import com.ade.domain.ProjectId
import com.ade.domain.ProjectIssues
import com.ade.domain.ProjectSummary
import com.ade.domain.ProjectTaskRequest
import com.ade.domain.Submission
import com.ade.domain.SubmissionKey
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskStage
import com.ade.domain.TaskSummary
import com.ade.domain.Viewer
import com.fasterxml.jackson.annotation.JsonFormat
import java.net.URI
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

// 프로젝트의 목록과 이슈를 보고 일을 맡기는 API.
@RestController
@ConditionalOnAppMode
class ProjectWorkController(
    private val getProjectBoard: GetProjectBoard,
    private val getProjectIssues: GetProjectIssues,
    private val submitProjectTask: SubmitProjectTask,
    private val submitProjectAnalysis: SubmitProjectAnalysis,
    private val gitHubSite: GitHubSite,
) {
    @GetMapping("/api/v1/projects")
    fun list(viewer: Viewer): List<ProjectSummaryResponse> = getProjectBoard.execute(viewer).map { ProjectSummaryResponse.from(it) }

    // GitHub의 열린 이슈와 거기에 맡긴 일. page는 1부터 센다. GitHub에 닿지 않으면 503이다.
    @GetMapping("/api/v1/projects/{id}/issues")
    fun issues(viewer: Viewer, @PathVariable id: String, @RequestParam(defaultValue = "1") page: Int): ProjectIssuesResponse {
        val found: ProjectIssues = getProjectIssues.execute(viewer, ProjectId(id), maxOf(page, 1) - 1)
        found.failure?.let { throw it }
        return ProjectIssuesResponse.from(found, gitHubSite)
    }

    // 새로 만들었으면 201, 진행 중이던 작업에 이었거나 같은 key로 이미 접수했으면 200이다.
    @PostMapping("/api/v1/projects/{id}/tasks")
    fun submitTask(
        viewer: Viewer, @PathVariable id: String, @RequestHeader(name = SUBMISSION_KEY, required = false) key: String?, @RequestBody request: ProjectTaskBody,
    ): ResponseEntity<ProjectWorkResponse> {
        val submission: Submission = submitProjectTask.execute(viewer, ProjectId(id), readKey(key), request.toRequest())
        val task: String = submission.task.id.value
        return respond(ProjectWorkResponse(task, submission.task.status.name, "/ui/tasks/$task"), submission.created, URI("/tasks/$task"))
    }

    // 답은 위와 같다.
    @PostMapping("/api/v1/projects/{id}/analyses")
    fun submitAnalysis(
        viewer: Viewer, @PathVariable id: String, @RequestHeader(name = SUBMISSION_KEY, required = false) key: String?, @RequestBody request: ProjectAnalysisBody,
    ): ResponseEntity<ProjectWorkResponse> {
        val submission: AnalysisSubmission = submitProjectAnalysis.execute(viewer, ProjectId(id), readKey(key), readIssueNumber(request.issueNumber), request.agent)
        val analysis: String = submission.analysis.id.value
        return respond(ProjectWorkResponse(analysis, submission.analysis.status.name, "/ui/analyses/$analysis"), submission.created, URI("/analyses/$analysis"))
    }

    private fun respond(body: ProjectWorkResponse, created: Boolean, location: URI): ResponseEntity<ProjectWorkResponse> =
        if (created) ResponseEntity.status(HttpStatus.CREATED).location(location).body(body) else ResponseEntity.ok(body)

    companion object {
        private const val SUBMISSION_KEY = "Idempotency-Key"

        // 적지 않았거나 올바르지 않으면 InvalidSubmissionKeyException이다. 화면도 쓴다.
        fun readKey(value: String?): SubmissionKey = SubmissionKey.of(value) ?: throw InvalidSubmissionKeyException()

        fun readIssueNumber(value: Int?): Int = value?.takeIf { it > 0 } ?: throw InvalidProjectWorkException()
    }
}

class ProjectTaskBody(
    val issueNumber: Int?,
    // 범위의 짧은 이름. 없으면 이슈 전체다.
    val scope: String?,
    // agent에 이슈 내용과 함께 넘길 지시.
    val instruction: String?,
    // 맡을 에이전트의 이름. 없으면 프로젝트의 설정에 적은 것이나 서버의 기본 에이전트다.
    val agent: String?,
    // 먼저 끝나야 할 작업의 id. 하나면 글로, 여럿이면 배열로 적는다. 모두 같은 프로젝트의 것이어야 한다.
    @param:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
    val afterTaskId: List<String?>?,
    // 이 이슈에 이미 맡긴 일 가운데 보고도 따로 맡기려는 것. 409(ADE-089)의 답에 나온 값 그대로다. 겹치는 것이 여기에 없으면 409다.
    val acknowledged: List<String?>?,
) {
    // 값의 규칙은 POST /tasks와 같다. 화면도 쓴다.
    fun toRequest(): ProjectTaskRequest {
        if (scope != null && !TaskOrder.SCOPE.matches(scope)) throw InvalidProjectWorkException()
        if (instruction != null && (instruction.isBlank() || instruction.length > TaskOrder.MAX_INSTRUCTION_LENGTH)) throw InvalidProjectWorkException()
        val seen: Set<String> = TaskController.readAcknowledged(acknowledged) ?: throw InvalidProjectWorkException()
        val after: List<TaskId> = TaskController.readPriors(afterTaskId) ?: throw InvalidProjectWorkException()
        return ProjectTaskRequest(ProjectWorkController.readIssueNumber(issueNumber), scope, instruction, agent, after, seen)
    }
}

class ProjectAnalysisBody(
    val issueNumber: Int?,
    // 없으면 프로젝트의 설정에 적은 것이나 서버의 기본 분석 에이전트다.
    val agent: String?,
)

// 접수한 작업이나 분석.
class ProjectWorkResponse(
    val id: String,
    val status: String,
    // 자세히 보는 화면의 주소.
    val link: String,
)

class ProjectSummaryResponse(
    val id: String,
    val repository: String,
    val isPrivate: Boolean,
    val state: String,
    // 상태나 설정을 바꾸는 요청에 expectedVersion으로 적는다.
    val version: Int,
    val blockedReason: String?,
    val waiting: Int,
    val running: Int,
    // 사람의 답을 기다리는 작업의 수.
    val question: Int,
    // 열려 있어 사람이 검토할 PR의 수.
    val review: Int,
    val failed: Int,
    // 아직 정하지 않은 제안이 있는 분석의 수.
    val undecidedAnalyses: Int,
    val link: String,
) {
    companion object {
        fun from(summary: ProjectSummary) = with(summary.project) {
            fun count(stage: TaskStage): Int = summary.counts[stage] ?: 0
            ProjectSummaryResponse(
                id.value, repository.name, repository.isPrivate, state.name, version, blockedReason,
                count(TaskStage.WAITING), count(TaskStage.RUNNING), count(TaskStage.QUESTION), count(TaskStage.REVIEW), count(TaskStage.FAILED), summary.undecided, "/ui/projects/${id.value}",
            )
        }
    }
}

class ProjectIssuesResponse(
    // 1부터 센다.
    val page: Int,
    val hasNext: Boolean,
    val issues: List<ProjectIssueResponse>,
) {
    companion object {
        fun from(found: ProjectIssues, site: GitHubSite) =
            ProjectIssuesResponse(found.page + 1, found.hasNext, found.issues.map { ProjectIssueResponse.from(it, site.issue(found.project.repository.name, it.issue.number)) })
    }
}

class ProjectIssueResponse(
    val number: Int,
    val title: String,
    val author: String,
    // 저장소에 권한이 있는 사람이나 서버가 쓴 이슈인지. 아니면 맡겨도 실패한다. Goal 자신의 이슈도 맡길 수 없어 false다.
    val isTrusted: Boolean,
    val updatedAt: Instant,
    val gitHubUrl: String,
    // 새로 맡긴 것부터다.
    val tasks: List<IssueTaskResponse>,
    val analyses: List<ProjectWorkResponse>,
) {
    companion object {
        fun from(work: IssueWork, url: String) = with(work.issue) {
            ProjectIssueResponse(
                number, title, author.login, isAssignable, updatedAt, url, work.tasks.map { IssueTaskResponse.from(it) }, work.analyses.map { linkOf(it) },
            )
        }

        private fun linkOf(entry: AnalysisEntry) = with(entry.analysis) { ProjectWorkResponse(id.value, status.name, "/ui/analyses/${id.value}") }
    }
}

class IssueTaskResponse(
    val id: String,
    val scope: String?,
    val status: String,
    // 아직 열지 않았으면 null이다. OPEN, MERGED, CLOSED
    val pullRequestState: String?,
    val prUrl: String?,
    // PullRequestResponse의 것과 같다.
    val afterMergeStatus: String?,
    val afterMergeRecovered: Boolean,
    val link: String,
) {
    companion object {
        fun from(summary: TaskSummary) = with(summary.task) { IssueTaskResponse(id.value, scope, status.name, summary.pullRequest?.state?.name, prUrl, summary.pullRequest?.baseCi?.status?.name, summary.pullRequest?.baseCi?.isRecovered == true, "/ui/tasks/${id.value}") }
    }
}

// 요청마다의 key가 없거나 올바르지 않다.
class InvalidSubmissionKeyException : RuntimeException()

// 요청 본문의 값이 올바르지 않다.
class InvalidProjectWorkException : RuntimeException()
