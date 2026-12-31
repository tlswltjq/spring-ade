package com.ade.domain

import com.ade.storage.InquiryRepository
import com.ade.storage.IssueTriageRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ReplyRepository
import com.ade.storage.TaskRepository
import java.time.Clock
import java.time.Instant
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

// 사람에게 묻고 답을 받는다. 화면, API, GitHub의 댓글로 온 답이 모두 여기로 온다. 먼저 온 답 하나만 받는다.
@Component
class InquiryDesk(
    private val inquiryRepository: InquiryRepository,
    private val taskRepository: TaskRepository,
    private val issueTriageRepository: IssueTriageRepository,
    private val taskMover: TaskMover,
    private val replyRepository: ReplyRepository,
    private val pullRequestWriter: PullRequestWriter,
    private val inquiryWithdrawer: InquiryWithdrawer,
    private val projectRepository: ProjectRepository,
    private val clock: Clock,
    private val retryingTransaction: RetryingTransaction,
) {
    fun read(id: InquiryId): Inquiry = inquiryRepository.find(id) ?: throw InquiryNotFoundException()

    // 그것이 물은 것 모두. 물은 차례다.
    fun findAll(subject: InquirySubject): List<Inquiry> = inquiryRepository.findAll(subject)

    // 답을 기다리는 것. 오래 기다린 것부터다.
    fun findOpen(workspaceId: WorkspaceId?): List<Inquiry> = inquiryRepository.findOpen(workspaceId)

    // 물은 일을 멈추는 트랜잭션 안에서 부른다. 이슈의 번호가 있으면 거기에 달 댓글도 적는다. 다는 것은 ReplySender가 한다.
    @Transactional(propagation = Propagation.MANDATORY)
    fun ask(draft: InquiryDraft): Inquiry {
        val inquiry: Inquiry = inquiryRepository.append(draft, Instant.now(clock))
        // 댓글은 App이 달아, 이름을 불러야 GitHub가 알려 준다. 설정 파일에 적은 저장소면 댓글을 다는 token의 주인이 곧 답할 사람이라 부르지 않는다.
        // 답할 사람이 정해져 있으면 그 사람만 부른다.
        val called: List<String> = draft.decider?.let { listOf(it) } ?: draft.repository.projectId?.let { projectRepository.findMembers(it) }.orEmpty()
        // 댓글을 적은 때를 물은 때와 같게 둔다. 열린 질문의 댓글인지 이것으로 안다(ReplyRepository.findUnsent).
        reply(inquiry, pullRequestWriter.inquiryAsked(inquiry, called, draft.note, UnansweredRemoval.of(draft), draft.guide), inquiry.askedAt)
        return inquiry
    }

    // 묻기 전에 PR의 리뷰로 이미 정했다. 물을 것과 답을 함께 적고, isTold면 묻는 댓글 대신 무엇을 승인으로 처리했는지만 알린다.
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(draft: InquiryDraft, answer: ReviewAnswer, isTold: Boolean = true): Inquiry {
        val inquiry: Inquiry = inquiryRepository.append(draft, Instant.now(clock))
        inquiryRepository.answer(inquiry.id, toAnswer(inquiry, answer.choice, answer.by, answer.url))
        val answered: Inquiry = read(inquiry.id)
        if (isTold) reply(answered, pullRequestWriter.approvalRecorded(answered), inquiry.askedAt)
        return answered
    }

    // 작업이 물은 것이고 남은 질문이 없으면 그 작업을 다시 기다리게 한다. 지시(GOAL)가 물은 것이면 답만 적는다. 이어 가는 것은 물은 쪽이 한다.
    // 같은 답을 다시 보내면 그대로 두고, 이미 다르게 답했으면 InquiryAlreadyAnsweredException, 답이 필요 없어졌으면 InquiryWithdrawnException이다.
    // url은 답한 댓글의 주소다. note는 답을 확인했다는 댓글에 덧붙일 글이다.
    // 프로젝트를 먼저 잠그고 승인 요청을 취소하는 쪽(withdrawMergeQuestions)과는 deadlock이 생길 수 있어 다시 실행한다.
    fun answer(id: InquiryId, choice: InquiryChoice, by: String?, url: String? = null, note: String? = null): Inquiry = retryingTransaction.execute { save(id, choice, by, url, note) }

    private fun save(id: InquiryId, choice: InquiryChoice, by: String?, url: String?, note: String?): Inquiry {
        // 물은 작업이나 분류를 먼저 잠근다. 작업을 취소하는 쪽(TaskMover)도 작업, 질문의 차례로 잠근다. 다르면 서로를 기다린다.
        // 바뀌는 값은 모두 잠그고 읽는다. MySQL은 그냥 읽으면 트랜잭션을 시작한 때의 값을 보여 준다.
        val subject: InquirySubject? = inquiryRepository.findSubject(id)
        val task: Task? = (subject as? InquirySubject.OfTask)?.let { taskRepository.lock(it.taskId) }
        if (subject is InquirySubject.Triage) issueTriageRepository.lock(subject.triageId)
        val inquiry: Inquiry = inquiryRepository.lock(id) ?: throw InquiryNotFoundException()
        val answer: InquiryAnswer = toAnswer(inquiry, choice, by, url)
        when (inquiry.status) {
            InquiryStatus.OPEN -> {}
            InquiryStatus.ANSWERED -> return if (inquiry.answer?.text == answer.text) inquiry else throw InquiryAlreadyAnsweredException(inquiry)
            InquiryStatus.WITHDRAWN -> throw InquiryWithdrawnException()
        }
        inquiryRepository.answer(id, answer)
        val answered: Inquiry = checkNotNull(inquiryRepository.lock(id))
        reply(answered, pullRequestWriter.inquiryAnswered(answered, note))
        if (task?.status == TaskStatus.ASKED && inquiryRepository.lockOpen(inquiry.subject).isEmpty()) taskMover.move(task, TaskStatus.QUEUED)
        if (subject is InquirySubject.Triage) issueTriageRepository.reopen(subject.triageId)
        return answered
    }

    // 앞에서 읽었을 때 열려 있던 질문이 아직 그런지. 부른 트랜잭션이 끝날 때까지 답을 받지 않는다. answer와 같은 차례로 잠근다.
    // 프로젝트를 잠근 채 부르면, 그때 화면에서 온 답과 서로 기다릴 수 있다. DB가 한쪽을 끊으므로 다음에 다시 보는 쪽에서만 부른다.
    @Transactional(propagation = Propagation.MANDATORY)
    fun isStillOpen(inquiry: Inquiry): Boolean {
        (inquiry.subject as? InquirySubject.OfTask)?.let { taskRepository.lock(it.taskId) }
        return inquiryRepository.lock(inquiry.id)?.isOpen == true
    }

    // 묻는 것과 선택지는 그대로 두고 배경과 추천만 고친다.
    @Transactional
    fun refresh(inquiry: Inquiry, content: InquiryContent) {
        val isSame: Boolean = with(inquiry.content) { background == content.background && recommended == content.recommended && reason == content.reason }
        if (!isSame) inquiryRepository.refresh(inquiry.id, content)
    }

    // 답이 필요 없어졌다. 작업은 상태를 바꿀 때 TaskMover가 거두므로 부르지 않아도 된다.
    @Transactional
    fun withdraw(subject: InquirySubject) = inquiryWithdrawer.withdraw(subject, Instant.now(clock))

    // 밖에서 연 PR을 병합할지 물은 것(Inquiry.decider)을 모두 거둔다. 더는 스스로 병합하지 않기로 했을 때 부른다. id가 없으면 모든 프로젝트의 것이다.
    @Transactional
    fun withdrawMergeQuestions(id: ProjectId? = null) =
        inquiryRepository.findOpen(workspaceId = null).filter { it.decider != null && (id == null || it.repository.projectId == id) }.map { it.subject }.distinct().forEach { withdraw(it) }

    // 이슈를 분류하다가 물은 것을 모두 거둔다. 이슈 자동 처리를 껐을 때 부른다. id가 없으면 모든 프로젝트의 것이다.
    @Transactional
    fun withdrawTriageQuestions(id: ProjectId? = null) = findOpenTriages(id).forEach { withdraw(it) }

    // 프로젝트를 보관했다. 되살려 활성화하면 처음부터 다시 분류한다(IssueCollector). 답을 받는 쪽(answer)과 같은 차례로 잠근다.
    @Transactional
    fun closeTriageQuestions(id: ProjectId) = findOpenTriages(id).forEach {
        issueTriageRepository.closeAsked(it.triageId, IssueTriage.ARCHIVED, Instant.now(clock))
        withdraw(it)
    }

    private fun findOpenTriages(id: ProjectId?): List<InquirySubject.Triage> = inquiryRepository.findOpenTriages(id).map { it.subject }.filterIsInstance<InquirySubject.Triage>().distinct()

    private fun toAnswer(inquiry: Inquiry, choice: InquiryChoice, by: String?, url: String?): InquiryAnswer {
        val text: String = inquiry.textOf(choice) ?: throw InquiryOptionNotFoundException()
        if (text.length > InquiryAnswer.MAX_LENGTH) throw InquiryAnswerTooLongException()
        return InquiryAnswer(text, (choice as? InquiryChoice.Option)?.number, by, Instant.now(clock), url)
    }

    private fun reply(inquiry: Inquiry, body: String, now: Instant = Instant.now(clock)) {
        if (inquiry.issueNumber != null) replyRepository.append(Reply.of(inquiry.repository, inquiry.issueNumber, body, now))
    }
}
