package com.ade.api

import com.ade.application.AcceptNoChange
import com.ade.application.CancelTask
import com.ade.application.GetTask
import com.ade.application.RetryTask
import com.ade.application.SubmitTask
import com.ade.domain.NoChange
import com.ade.domain.Submission
import com.ade.domain.Task
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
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
import org.springframework.web.bind.annotation.RestController

@RestController
class TaskController(
    private val submitTask: SubmitTask,
    private val getTask: GetTask,
    private val retryTask: RetryTask,
    private val cancelTask: CancelTask,
    private val acceptNoChange: AcceptNoChange,
) {
    // 작업을 접수한다. 새로 만들었으면 201, 같은 저장소, 이슈, 범위에 진행 중인 작업이 있어 그것을 돌려주면 200이다.
    // 그 작업의 지시나 에이전트, 순서가 다르면 409다.
    @PostMapping("/tasks")
    fun submit(@RequestBody request: TaskRequest): ResponseEntity<TaskResponse> {
        val repo: String = request.repo?.takeIf { REPO.matches(it) } ?: throw InvalidTaskRequestException()
        val issue: Int = request.issue?.takeIf { it > 0 } ?: throw InvalidTaskRequestException()

        validate(request.scope, request.instruction)
        return respond(submitTask.execute(repo, issue, request.scope, request.instruction, request.agent, readPriors(request.after) ?: throw InvalidTaskRequestException(), readAcknowledged(request.acknowledged) ?: throw InvalidTaskRequestException()))
    }

    @GetMapping("/tasks/{id}")
    fun get(@PathVariable id: String, viewer: Viewer?): TaskDetailResponse = TaskDetailResponse.from(getTask.execute(TaskId(id), viewer))

    @GetMapping("/tasks/{id}/handoff")
    fun handoff(@PathVariable id: String, viewer: Viewer?): TaskHandoffResponse =
        TaskHandoffResponse.from(getTask.execute(TaskId(id), viewer))

    // 실패했거나 취소한 작업을 다시 기다리게 한다.
    @PostMapping("/tasks/{id}/retry")
    fun retry(@PathVariable id: String, viewer: Viewer?): TaskResponse = TaskResponse.from(retryTask.execute(TaskId(id), viewer))

    // 기다리는 작업이면 바로 CANCELED가 되고 200이다. 실행 중이면 취소를 받아 두고 202다. 곧 멈추고 CANCELED가 된다.
    @PostMapping("/tasks/{id}/cancel")
    fun cancel(@PathVariable id: String, viewer: Viewer?): ResponseEntity<TaskResponse> {
        val task: Task = cancelTask.execute(TaskId(id), viewer)
        return ResponseEntity.status(if (task.cancelRequested) HttpStatus.ACCEPTED else HttpStatus.OK).body(TaskResponse.from(task))
    }

    // 바꿀 것이 없다고 끝났지만 확인되지 않은 작업을 끝난 것으로 한다. 이 작업을 기다리던 작업이 시작한다. 이미 그렇게 했으면 그대로 200이다.
    @PostMapping("/tasks/{id}/accept")
    fun accept(@PathVariable id: String, viewer: Viewer?): TaskResponse = TaskResponse.from(acceptNoChange.execute(TaskId(id), viewer))

    companion object {
        // GitHub의 "owner/name". 길이는 table의 repo column(200자)에 맞춘다.
        val REPO = Regex("(?=.{3,200}$)[A-Za-z0-9-]+/[A-Za-z0-9._-]+")

        // 적지 않은 것(null)은 보지 않는다.
        fun validate(scope: String?, instruction: String?) {
            if (scope != null && !TaskOrder.SCOPE.matches(scope)) {
                throw InvalidTaskRequestException()
            }
            if (instruction != null && (instruction.isBlank() || instruction.length > TaskOrder.MAX_INSTRUCTION_LENGTH)) {
                throw InvalidTaskRequestException()
            }
        }

        // 적지 않았으면 비어 있다. null이 섞였거나 너무 많으면 null이다. 있는 작업인지는 접수할 때 본다.
        fun readPriors(ids: List<String?>?): List<TaskId>? {
            val found: List<TaskId> = ids.orEmpty().filterNotNull().map { TaskId(it) }
            return found.distinct().takeIf { found.size == ids.orEmpty().size && it.size <= TaskOrder.MAX_PRIORS }
        }

        // 적지 않았으면 비어 있다. 이 서버가 알려 준 모양(WorkOverlap.mark)이 아닌 것이 있거나 너무 많으면 null이다.
        fun readAcknowledged(marks: List<String?>?): Set<String>? {
            val found: List<String> = marks.orEmpty().filterNotNull().filter { MARK.matches(it) }
            return found.toSet().takeIf { found.size == marks.orEmpty().size && found.size <= MAX_ACKNOWLEDGED }
        }

        private const val MAX_ACKNOWLEDGED = 500
        private val MARK = Regex("[A-Za-z0-9_]{1,36}:[A-Z_]{1,20}")

        // 새로 만들었으면 201, 이미 있던 작업이면 200이다.
        fun respond(submission: Submission): ResponseEntity<TaskResponse> {
            val body: TaskResponse = TaskResponse.from(submission.task)
            if (!submission.created) {
                return ResponseEntity.ok(body)
            }
            return ResponseEntity.status(HttpStatus.CREATED).location(URI("/tasks/${body.id}")).body(body)
        }
    }
}

class TaskRequest(
    val repo: String?,
    val issue: Int?,
    // 범위의 짧은 이름. 없으면 이슈 전체다.
    val scope: String?,
    // agent에 이슈 내용과 함께 넘길 지시.
    val instruction: String?,
    // 맡을 에이전트의 이름. 없으면 기본 에이전트다.
    val agent: String?,
    // 먼저 끝나야 할 작업의 id. 하나면 글로, 여럿이면 배열로 적는다. 그 작업들의 PR이 모두 병합되면 시작한다. 없으면 바로 시작할 수 있다.
    @param:JsonFormat(with = [JsonFormat.Feature.ACCEPT_SINGLE_VALUE_AS_ARRAY])
    val after: List<String?>?,
    // 이 이슈에 이미 맡긴 일 가운데 보고도 따로 맡기려는 것. 409(ADE-089)의 답에 나온 값 그대로다. 겹치는 것이 여기에 없으면 409다.
    val acknowledged: List<String?>?,
)

class TaskResponse(
    val id: String,
    val repo: String,
    val issue: Int,
    val scope: String?,
    val instruction: String?,
    val agent: String?,
    // 먼저 끝나야 할 작업의 id. 없으면 비어 있다.
    val after: List<String>,
    val baseBranch: String,
    val status: String,
    // 취소를 받아 멈추는 중이다.
    val cancelRequested: Boolean,
    val failureReason: String?,
    val prUrl: String?,
    // 바꿀 것이 없다는 말을 서버가 어디까지 확인했는지. NO_CHANGES가 아니거나, 확인하기 전에 끝난 작업이면 null이다.
    val noChange: NoChangeResponse?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        fun from(task: Task): TaskResponse = TaskResponse(
            id = task.id.value,
            repo = task.repo,
            issue = task.issueNumber,
            scope = task.scope,
            instruction = task.instruction,
            agent = task.agentName,
            after = task.after.map { it.value },
            baseBranch = task.baseBranch,
            status = task.status.name,
            cancelRequested = task.cancelRequested,
            failureReason = task.failureReason,
            prUrl = task.prUrl,
            noChange = task.noChange?.let { NoChangeResponse.from(it) },
            createdAt = task.createdAt,
            updatedAt = task.updatedAt,
        )
    }
}

class NoChangeResponse(
    // CONFIRMED, UNCHECKED, EXPLAINED, UNCONFIRMED, ACCEPTED 가운데 하나. EXPLAINED와 UNCONFIRMED면 이 작업을 기다리는 작업을 시작하지 않는다.
    val result: String,
    val note: String,
    // 에이전트가 적은 이유과, 근거로 든 것 가운데 저장소에 있는 것.
    val reason: String?,
    val evidence: List<String>,
    val acceptedBy: String?,
    val acceptedAt: Instant?,
) {
    companion object {
        fun from(noChange: NoChange) = with(noChange) { NoChangeResponse(result.name, note, reason, evidence, acceptedBy, acceptedAt) }
    }
}

// 요청 본문의 값이 올바르지 않다.
class InvalidTaskRequestException : RuntimeException()
