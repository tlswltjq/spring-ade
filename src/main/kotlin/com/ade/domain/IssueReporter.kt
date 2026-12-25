package com.ade.domain

import com.ade.storage.IssueRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskAttemptRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component

// 이슈의 댓글로 맡긴 일을 맡았는지, 어떻게 끝났는지 이슈에 달 댓글을 적어 둔다. 맡거나 끝내는 트랜잭션 안에서 부른다. 다는 것은 ReplySender가 한다.
@Component
class IssueReporter(
    private val issueRequestRepository: IssueRequestRepository,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val clock: Clock,
) {
    fun accepted(task: Task) = append(task.repo, task.issueNumber, pullRequestWriter.taskAccepted(task))

    fun refused(repo: String, comment: PostedComment, reason: String) = append(repo, comment.issueNumber, pullRequestWriter.taskRefused(comment.remark.url, reason))

    // API로 맡긴 작업이면 하지 않는다.
    fun ended(task: Task) {
        if (issueRequestRepository.exists(task.id)) append(task.repo, task.issueNumber, pullRequestWriter.taskReport(task, taskAttemptRepository.findAll(task.id).lastOrNull()?.finalResponse))
    }

    private fun append(repo: String, number: Int, body: String) = replyRepository.append(Reply.of(repo, number, body, Instant.now(clock)))
}
