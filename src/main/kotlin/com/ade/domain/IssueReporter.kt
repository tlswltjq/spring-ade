package com.ade.domain

import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueRequestRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskAttemptRepository
import com.ade.storage.UnfinishedChangeRepository
import java.time.Clock
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

// 이슈의 댓글이나 라벨로 맡긴 일을 맡았는지, 어떻게 끝났는지 이슈에 달 댓글을 적어 둔다. 맡거나 끝내는 트랜잭션 안에서 부른다. 다는 것은 ReplySender가 한다.
@Component
class IssueReporter(
    private val issueRequestRepository: IssueRequestRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val priorTaskReader: PriorTaskReader,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val workOverlaps: WorkOverlaps,
    private val analysisReader: AnalysisReader,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val unfinishedChangeRepository: UnfinishedChangeRepository,
    // worker를 끈 서버에는 없다.
    private val diskGuard: ObjectProvider<DiskGuard>,
    private val clock: Clock,
) {
    // followers는 이 작업을 기다리도록 바꾼 작업들이다.
    fun accepted(task: Task, followers: List<Task>) {
        append(task.repository, task.issueNumber, pullRequestWriter.taskAccepted(task, priorTaskReader.read(task.after), followers, isDiskShort()))
    }

    fun refused(repository: RepositoryRef, comment: PostedComment, reason: String) = append(repository, comment.issueNumber, pullRequestWriter.taskRefused(comment.remark.url, reason))

    // Goal의 이슈에 쓴 댓글이 시킨 것을 했거나 하지 못했다.
    fun goalCommanded(repository: RepositoryRef, comment: PostedComment, result: String) = append(repository, comment.issueNumber, "[댓글](${comment.remark.url}): $result")

    // 이슈를 목표로 시작했다. mergesByServer면 그 PR을 서버가 스스로 병합한다.
    fun goalStarted(repository: RepositoryRef, comment: PostedComment, goal: Goal, mergesByServer: Boolean) = append(repository, comment.issueNumber, pullRequestWriter.goalStarted(goal, mergesByServer, isDiskShort()))

    fun answerRefused(repository: RepositoryRef, comment: PostedComment, reason: String) = append(repository, comment.issueNumber, pullRequestWriter.answerRefused(comment.remark.url, reason))

    fun answerNeeded(repository: RepositoryRef, comment: PostedComment, open: List<Inquiry>) = append(repository, comment.issueNumber, pullRequestWriter.answerNeeded(comment, open))

    // API로 맡긴 작업이면 하지 않는다.
    fun ended(task: Task) {
        val isAssigned: Boolean = issueAssignmentRepository.exists(task.id)
        if (!isAssigned && !issueRequestRepository.exists(task.id)) return
        val last: AttemptRecord? = taskAttemptRepository.findAll(task.id).lastOrNull()
        val report: String = pullRequestWriter.taskReport(task, last?.finalResponse, isShared = workOverlaps.findOpen(task).isNotEmpty(), isAssigned)
        // 앞선 시도의 것은 그때 알렸다.
        val unfinished: UnfinishedChange? = if (task.status == TaskStatus.FAILED) last?.let { unfinishedChangeRepository.find(it.id) } else null
        append(task.repository, task.issueNumber, if (unfinished == null) report else "$report\n\n${pullRequestWriter.unfinishedReport(unfinished)}")
    }

    // created가 아니면 진행 중이던 분석의 결과를 기다리게 한 것이다.
    fun accepted(submission: AnalysisSubmission) = with(submission.analysis) { append(repository, issueNumber, pullRequestWriter.analysisAccepted(submission, isDiskShort())) }

    // 상태와 제안을 저장한 뒤에 부른다. API로 맡긴 분석이면 하지 않는다.
    fun ended(id: AnalysisId) {
        if (!issueRequestRepository.exists(id)) return
        val record: AnalysisRecord = analysisReader.read(id)
        append(record.analysis.repository, record.analysis.issueNumber, pullRequestWriter.analysisReport(record))
    }

    private fun isDiskShort(): Boolean = diskGuard.ifAvailable?.findShortage() != null

    private fun append(repository: RepositoryRef, number: Int, body: String) = replyRepository.append(Reply.of(repository, number, body, Instant.now(clock)))
}
