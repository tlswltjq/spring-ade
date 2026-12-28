package com.ade.domain

import com.ade.ConditionalOnAppMode
import com.ade.storage.ProjectRepository
import java.time.Instant
import org.springframework.stereotype.Component

// Goal이 사람에게 묻고 답을 읽는다. 답은 화면, API, Goal의 이슈에 단 댓글로 오고 InquiryDesk가 받아 적는다.
@Component
@ConditionalOnAppMode
class GoalQuestions(
    private val inquiryDesk: InquiryDesk,
    private val projectRepository: ProjectRepository,
) {
    // 부르는 쪽의 트랜잭션 안에서 부른다.
    fun ask(goal: Goal, ask: GoalAsk) {
        val project: Project = checkNotNull(projectRepository.find(goal.projectId))
        inquiryDesk.ask(InquiryDraft(subject(goal.id), project.ref, goal.issue.number, contentOf(ask)))
    }

    // 답을 기다리는 같은 질문의 배경과 추천을 지금의 것으로 고친다. 그사이 답이 왔으면 그대로 둔다. GitHub에 단 댓글은 고치지 않는다.
    fun refresh(id: GoalId, ask: GoalAsk) {
        val content: InquiryContent = contentOf(ask)
        inquiryDesk.findAll(subject(id)).lastOrNull()?.takeIf { it.status == InquiryStatus.OPEN && it.content.question == content.question && it.content.options == content.options }
            ?.let { inquiryDesk.refresh(it, content) }
    }

    private fun contentOf(ask: GoalAsk): InquiryContent = InquiryContent.of(ask.question, ask.background, ask.options, ask.recommended, ask.reason)

    // 물은 차례대로다.
    fun findAll(id: GoalId): List<GoalAnswer> = inquiryDesk.findAll(subject(id)).map { GoalAnswer(it.content.question, it.answer?.text, it.status == InquiryStatus.OPEN, it.answer?.answeredAt, chosenOf(it)) }

    // 화면과 API에 보여 줄 것까지 모두.
    fun findInquiries(id: GoalId): List<Inquiry> = inquiryDesk.findAll(subject(id))

    // 답을 기다리지 않기로 했다. 부르는 쪽의 트랜잭션 안에서 부른다.
    fun withdraw(id: GoalId) = inquiryDesk.withdraw(subject(id))

    private fun chosenOf(inquiry: Inquiry): String? = with(inquiry) { answer?.option?.let { content.options.getOrNull(it - 1) } ?: answer?.text?.takeIf { it in content.options } }

    private fun subject(id: GoalId) = InquirySubject.Goal(id.value)
}

class GoalAsk(
    val question: String,
    // 왜 묻는지. 지금까지 한 것.
    val background: String,
    // 2개부터 4개까지.
    val options: List<String>,
    // 추천하는 선택지. 1부터 센다. 고르기 전에 할 것이 있으면 없다.
    val recommended: Int?,
    val reason: String,
)

// 물은 것 하나.
class GoalAnswer(
    val question: String,
    // 아직 답하지 않았으면 없다. 고른 선택지의 글이나 직접 쓴 글이다. 고른 것에 덧붙인 말도 들어 있다.
    val answer: String?,
    val isOpen: Boolean,
    // 답한 때. 답이 있으면 있다. 답한 뒤에는 요구 사항을 다시 적을 수 있다(GoalPlanTerms).
    val answeredAt: Instant? = null,
    // 물을 때 낸 선택지 가운데 고른 것. 글로 똑같이 적은 것도 든다. 덧붙인 말은 들어 있지 않다. 무엇을 골랐는지는 answer가 아니라 이것으로 견준다.
    val chosen: String? = null,
) {
    // 고른 것에 조건을 덧붙였다.
    val hasAddition: Boolean get() = chosen != null && answer != chosen
}
