package com.ade.api

import com.ade.application.GetTask
import com.ade.application.SubmitTask
import com.ade.domain.Submission
import com.ade.domain.Task
import com.ade.domain.TaskId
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
) {
    // 작업을 접수한다. 새로 만들었으면 201, 같은 저장소와 이슈에 진행 중인 작업이 있어 그것을 돌려주면 200이다.
    @PostMapping("/tasks")
    fun submit(@RequestBody request: TaskRequest): ResponseEntity<TaskResponse> {
        val repo: String = request.repo?.takeIf { REPO.matches(it) } ?: throw InvalidTaskRequestException()
        val issue: Int = request.issue?.takeIf { it > 0 } ?: throw InvalidTaskRequestException()

        val submission: Submission = submitTask.execute(repo, issue)

        val body: TaskResponse = TaskResponse.from(submission.task)
        if (!submission.created) {
            return ResponseEntity.ok(body)
        }
        return ResponseEntity.status(HttpStatus.CREATED).location(URI("/tasks/${body.id}")).body(body)
    }

    @GetMapping("/tasks/{id}")
    fun get(@PathVariable id: String): TaskResponse = TaskResponse.from(getTask.execute(TaskId(id)))

    companion object {
        // GitHub의 "owner/name". 길이는 table의 repo column(200자)에 맞춘다.
        private val REPO = Regex("(?=.{3,200}$)[A-Za-z0-9-]+/[A-Za-z0-9._-]+")
    }
}

class TaskRequest(
    val repo: String?,
    val issue: Int?,
)

class TaskResponse(
    val id: String,
    val repo: String,
    val issue: Int,
    val baseBranch: String,
    val status: String,
    val failureReason: String?,
    val prUrl: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        fun from(task: Task): TaskResponse = TaskResponse(
            id = task.id.value,
            repo = task.repo,
            issue = task.issueNumber,
            baseBranch = task.baseBranch,
            status = task.status.name,
            failureReason = task.failureReason,
            prUrl = task.prUrl,
            createdAt = task.createdAt,
            updatedAt = task.updatedAt,
        )
    }
}

// 요청 본문의 값이 올바르지 않다.
class InvalidTaskRequestException : RuntimeException()
