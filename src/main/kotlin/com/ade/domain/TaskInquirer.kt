package com.ade.domain

import com.ade.ConditionalOnWorker
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.TaskAttemptRepository
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper

// 작업을 하던 agent가 사람에게 물은 것을 적고 작업을 멈춘다. 답이 온 뒤의 시도에는 그때까지의 질문과 답을 넘긴다.
@Component
@ConditionalOnWorker
class TaskInquirer(
    private val taskReader: TaskReader,
    private val taskFixReader: TaskFixReader,
    private val pullRequestReader: PullRequestReader,
    private val inquiryRepository: InquiryRepository,
    private val issueAssignmentRepository: IssueAssignmentRepository,
    private val inquiryDesk: InquiryDesk,
    private val taskAttemptRepository: TaskAttemptRepository,
    private val taskMover: TaskMover,
    private val workspaceManager: WorkspaceManager,
    private val workspaceCleaner: WorkspaceCleaner,
    private val policy: InquiryPolicy,
    private val jsonMapper: JsonMapper,
    private val transactionTemplate: TransactionTemplate,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // agent가 물었으면 true다. 이때는 검증하거나 push하지 않는다. 서버가 멈췄다 켜져도 다시 부를 수 있게 응답은 DB에서 읽는다.
    fun ask(task: Task): Boolean {
        val attempt: AttemptRecord = taskReader.readHistory(task.id).attempts.last()
        val question: AgentQuestion = AgentQuestion.read(attempt.finalResponse, jsonMapper) ?: return false
        val fix: TaskFix? = taskFixReader.findCurrent(task)
        // PR을 고치다 물은 것은 시킨 사람이 보고 있는 PR에서 묻는다.
        val number: Int = if (fix == null) task.issueNumber else checkNotNull(pullRequestReader.find(task.id)).number
        // `ade` 라벨로 맡긴 이슈면 그때 본 등급을 쓴다. 다른 방법으로 맡긴 작업의 등급은 모른다.
        val draft = InquiryDraft(InquirySubject.OfTask(task.id), task.repository, number, question.content, attempt.id, grade = issueAssignmentRepository.findByTask(task.id)?.grade)
        transactionTemplate.executeWithoutResult {
            if (inquiryRepository.countAsked(task.id) >= policy.maxQuestions) {
                val reason = "확인을 요청할 수 있는 횟수(${policy.maxQuestions}번)를 모두 사용했지만 결정이 필요한 사항이 남아 있습니다. 이슈에 답변을 작성하고 작업을 다시 맡겨 주세요. 남은 질문: ${question.content.question}"
                taskAttemptRepository.reject(attempt.id, reason)
                taskMover.move(task, TaskStatus.FAILED, TaskFailure(FailureCause.QUESTIONS, reason))
            } else if (taskMover.move(task, TaskStatus.ASKED).status == TaskStatus.ASKED) {
                val inquiry: Inquiry = inquiryDesk.ask(draft)
                // 답이 오면 이 결과를 push하지 않고 agent를 다시 실행한다.
                taskAttemptRepository.reject(attempt.id, "답변을 요청했습니다(${inquiry.id.label}).")
                log.info("사람에게 물었다: task={}, inquiry={}", task.id.value, inquiry.id.value)
            }
        }
        // 고친 것이 없으면 언제 올지 모르는 답을 기다리며 디스크를 쓰지 않는다. 이어 갈 때 기준 branch의 최신 commit에서 새로 만든다.
        if (hasNoChanges(task)) workspaceCleaner.clean(task)
        return true
    }

    // attempt가 시작할 때 agent에 알려 줄 것.
    fun consult(history: TaskHistory, attempt: TaskAttempt): Consultation {
        val current: Set<AttemptId> = history.attempts.filter { it.fixNumber == attempt.fixNumber }.map { it.id }.toSet()
        val (answered: List<Inquiry>, answeredBefore: List<Inquiry>) = history.inquiries.filter { it.answer != null && it.decider == null }.partition { it.attemptId in current }
        val last: AttemptRecord? = history.findAskedBefore(attempt)
        val question: AgentQuestion? = AgentQuestion.read(last?.finalResponse, jsonMapper)
        return Consultation(
            answered, answeredBefore, question?.notes,
            unanswered = question?.content?.takeIf { answered.none { it.attemptId == last?.id } },
            remaining = maxOf(policy.maxQuestions - inquiryRepository.countAsked(history.task.id), 0),
        )
    }

    private fun hasNoChanges(task: Task): Boolean = try {
        workspaceManager.exists(task) && workspaceManager.changedFiles(task).isEmpty()
    } catch (e: Exception) {
        rethrowIfInterrupted(e)
        // 질문은 이미 적었다. 작업 공간은 그대로 두어도 된다.
        log.warn("바뀐 파일을 보지 못해 작업 공간을 둔다: task={}", task.id.value, e)
        false
    }
}
