package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.ConditionalOnWorker
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

// 답변 없이 needs-human 라벨을 뗀 사람에게 그 이슈나 PR을 넘긴다. 라벨을 뗀 것은 그 일을 직접 맡겠다는 뜻으로 본다.
// 그 사람을 담당자로 지정하고, 거기에서 기다리던 질문과 그 질문을 한 작업을 취소한다. 담당자가 있는 이슈는 ADE가 시작하지 않는다(OpenIssue.isForAde).
@Component
@ConditionalOnAppMode
@ConditionalOnWorker
class IssueHandover(
    private val issueTracker: IssueTracker,
    private val taskRepository: TaskRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val inquiryDesk: InquiryDesk,
    private val inquiryWithdrawer: InquiryWithdrawer,
    private val taskMover: TaskMover,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val projectGate: ProjectGate,
    private val transactionTemplate: TransactionTemplate,
    private val clock: Clock,
) {
    // 담당자로 지정하지 못했으면 false다. 이때는 아무것도 취소하지 않는다. 도중에 멈춰 다시 불러도 결과가 같다.
    fun handOver(repository: RepositoryRef, number: Int, questions: List<Inquiry>, login: String): Boolean {
        if (!issueTracker.assign(repository, number, login)) return false
        transactionTemplate.executeWithoutResult {
            // 프로젝트를 잠근 뒤에 작업과 질문을 잠근다(LabelAnswerer.submit과 같다).
            if (!projectGate.lockReady(repository)) throw RepositoryNotAllowedException()
            val now: Instant = Instant.now(clock)
            // 그사이 화면에서 답했거나 이미 취소한 질문은 그대로 둔다.
            val canceled: List<Inquiry> = questions.groupBy { it.subject }.flatMap { (subject, asked) -> cancel(subject, asked, now) }
            if (canceled.isEmpty()) return@executeWithoutResult
            // 작업을 취소했다는 댓글보다 앞에 오게, 취소하기 전의 시각으로 적는다.
            replyRepository.append(Reply.of(repository, number, pullRequestWriter.handedOver(login, canceled), now))
        }
        return true
    }

    // 답을 받는 쪽(InquiryDesk)과 같은 순서로 잠근다. 취소한 질문을 돌려준다.
    private fun cancel(subject: InquirySubject, asked: List<Inquiry>, now: Instant): List<Inquiry> = when (subject) {
        is InquirySubject.OfTask -> {
            val task: Task? = taskRepository.lock(subject.taskId)
            val open: List<Inquiry> = asked.filter { inquiryDesk.isStillOpen(it) }
            // 넘겼다는 댓글 하나로 알리므로 질문마다 따로 알리지 않는다. 열린 질문이 남아 있지 않아야 작업을 옮길 때 다시 알리지 않는다.
            if (open.isNotEmpty()) inquiryWithdrawer.withdraw(subject, now, notifies = false)
            if (open.isNotEmpty() && task?.status == TaskStatus.ASKED) {
                taskMover.move(task, TaskStatus.CANCELED)
                // 취소한 작업을 라벨에서 푼다(AssignmentStopper와 같다).
                issueAssignmentRepository.release(task.id, now)
            }
            open
        }
        is InquirySubject.Triage -> {
            issueTriageRepository.lock(subject.triageId)
            // 분류는 끝난 것으로 둔다. 닫힌 것으로 바꾸면 다음 차례에 다시 분류해 또 묻는다(IssueTriageRepository.reviveClosed).
            asked.filter { inquiryDesk.isStillOpen(it) }.also { if (it.isNotEmpty()) inquiryWithdrawer.withdraw(subject, now, notifies = false) }
        }
        // 목표의 질문은 넘기지 않는다(UnansweredRemoval.ASK_AGAIN).
        is InquirySubject.Goal -> emptyList()
    }
}
