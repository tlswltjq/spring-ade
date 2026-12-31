package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// 분류한 결과를 알리는 이슈 댓글과, 사람에게 물을 글을 쓴다.
@Component
@ConditionalOnAppMode
class TriageCommentWriter(private val pullRequestWriter: PullRequestWriter = PullRequestWriter()) {
    // asked는 앞에서 이 이슈를 분류하며 사람에게 물은 것이고, obstacle은 분류하는 사이에 달라진 것이다.
    fun classified(result: TriageResult, asked: List<Inquiry> = emptyList(), obstacle: AskingObstacle? = null): String = report(
        result,
        (if (result.decision == TriageDecision.WORK) describeCriteria(result, asked) else "") + nextStep(result) + when {
            result.decision == TriageDecision.WORK -> ""
            obstacle == AskingObstacle.STARTED -> " 이미 시작한 작업은 이 판단과 상관없이 계속합니다."
            asked.isNotEmpty() -> RELABEL
            else -> REGARDLESS
        },
    )

    // 사람이 답해야 하지만 묻지 않는다.
    fun notAsked(result: TriageResult, obstacle: AskingObstacle): String = report(
        result,
        listOfNotNull(draftOf(result)).joinToString("") { "$it\n\n" } + when (obstacle) {
            AskingObstacle.TURNED_OFF, AskingObstacle.ARCHIVED -> "작업하기 전에 위의 내용을 정해야 합니다. 이슈 자동 처리가 꺼져 있어 답변을 받지 않습니다."
            AskingObstacle.STARTED -> "이 이슈의 작업을 이미 시작해 답변을 기다리지 않습니다. 전달할 내용이 있으면 작업 결과를 확인할 때 반영해 주세요."
        },
    )

    private fun report(result: TriageResult, next: String): String = buildString {
        appendLine("${TriageResult.REPORT_TITLE} ${result.decision.label}\n")
        // 줄의 첫머리에 두지 않는다. 제목이나 목록처럼 보이는 글로 시작할 수 있다.
        appendLine("판단 이유: ${result.reason}\n")
        appendLine("- 종류: `${result.kind.text}`")
        appendLine("- 등급: ${result.grade.description}\n")
        appendLine(next)
        append("\n$FOOTER")
    }

    // 승인한 완료 조건을 다시 적는다. 초안은 질문에, 승인은 답에 따로 있어, 작업할 agent와 리뷰어가 무엇이 정해졌는지 한곳에서 볼 수 없다.
    private fun describeCriteria(result: TriageResult, asked: List<Inquiry>): String {
        val decided: Inquiry? = asked.lastOrNull { isApproval(it) } ?: asked.lastOrNull { asksCriteria(it) && it.answer != null }
        val draft: String? = decided?.content?.background?.substringAfter(DRAFT_TITLE, missingDelimiterValue = "")?.ifEmpty { null }
        return when {
            decided != null && isApproval(decided) -> "완료 조건(${decided.id.label}에서 승인):\n\n$draft\n\n답변에 덧붙인 말이 있으면 그 말을 우선합니다.\n\n"
            // 글로 쓴 답이 초안을 받아들인 것인지 고친 것인지는 서버가 알 수 없다. 둘 다 적는다.
            decided != null && !result.lacksCriteria -> "완료 조건은 ${decided.id.label}의 답변에서 정했습니다." + (draft?.let { " 답변이 질문할 때의 초안과 다르면 답변을 따릅니다." } ?: "") +
                "\n\n답변:\n\n${pullRequestWriter.quote(checkNotNull(decided.answer).text).lines().joinToString("\n") { "> $it" }}\n\n" + (draft?.let { "질문할 때의 초안:\n\n$it\n\n" } ?: "")
            result.lacksCriteria && result.criteria.isNotEmpty() -> "이슈에 사람이 쓰거나 승인한 완료 조건이 없어 초안을 작성했습니다. 아직 승인받지 않은 내용이므로, 맞지 않으면 완료 조건을 댓글로 적어 주세요.\n\n${draftOf(result)}\n\n"
            else -> ""
        }
    }

    // 모델이 쓴 초안. 항목마다 한 줄이고 제목이나 다른 목록이 되는 표시는 빠져 있다(TriageAnswerReader).
    private fun draftOf(result: TriageResult): String? = result.criteria.ifEmpty { null }?.joinToString("\n", prefix = "완료 조건 초안:\n\n") { "- $it" }

    // 이유는 ADE의 화면에만 보여 준다. 모델의 API가 보낸 오류에는 공개하면 안 되는 값이 있을 수 있다.
    fun failed(): String =
        "### 이슈를 분류하지 못했습니다\n\n자세한 이유는 ADE의 '이슈 자동 처리' 화면에 있습니다. 더는 자동으로 분류하지 않으니 종류와 등급 라벨을 직접 붙여 주세요."

    // 사람이 답해야 할 때 물을 것.
    fun question(result: TriageResult): InquiryContent = if (result.decision == TriageDecision.NEEDS_CRITERIA) criteriaQuestion(result) else InquiryContent.of(
        question = if (result.decision == TriageDecision.NEEDS_INFO) "부족한 내용을 알려 주세요." else "어떤 방향으로 진행할지 정해 주세요.",
        background = "판단 이유: ${result.reason}",
        options = result.options.ifEmpty { listOf(if (result.decision == TriageDecision.NEEDS_INFO) "현재 이슈의 내용만으로 판단해 진행합니다." else "이슈의 내용에 가장 맞는 방향을 ADE가 골라 진행합니다.") },
        recommended = 1,
    )

    // 초안이 있으면 1번으로 답해 승인한다. 댓글 없이 라벨만 떼는 것은 승인이 아니다. T2의 질문이라 라벨을 뗀 사람에게 넘긴다(UnansweredRemoval).
    private fun criteriaQuestion(result: TriageResult): InquiryContent {
        val draft: String? = draftOf(result)
        return InquiryContent.of(
            question = if (draft == null) WRITE_CRITERIA else CONFIRM_CRITERIA,
            background = "판단 이유: ${result.reason}\n\n이슈에 사람이 쓰거나 승인한 완료 조건이 없어 작업을 시작하지 않았습니다. 완료 조건을 정하면 시작합니다." + (draft?.let { " 초안에서 바꿀 내용이 있으면 답변에 적어 주세요.\n\n$it" } ?: " 무엇이 되면 끝난 것인지 적어 주세요."),
            options = if (draft == null) emptyList() else listOf(APPROVE_CRITERIA),
            recommended = if (draft == null) null else 1,
        )
    }

    // 질문의 댓글에 덧붙일 글.
    fun note(result: TriageResult, triage: IssueTriage): String = buildString {
        append("분류 결과: ${result.decision.label} (종류 `${result.kind.text}`, 등급 ${result.grade.name}). 종류와 등급은 답변을 반영해 다시 분류한 뒤에 라벨로 붙입니다.")
        if (!triage.isTrusted) append("\n\n이슈를 등록한 분은 부족한 내용을 이슈 본문에 추가해 주세요. 저장소에 쓰기 권한이 없는 분의 댓글은 답변으로 처리하지 않습니다.")
    }

    // 분류하지 못한 이유는 failed와 같이 화면에만 보여 준다.
    fun failedQuestion(): InquiryContent = InquiryContent.of(
        question = "이슈를 분류하지 못했습니다. 다시 분류할까요?",
        background = "자세한 이유는 ADE의 '이슈 자동 처리' 화면에 있습니다. 분류하지 않고 바로 맡기려면 `ade` 라벨을 새로 붙여 주세요. 이미 붙어 있으면 뗐다가 다시 붙여 주세요.",
        options = listOf(RETRY),
        recommended = 1,
    )

    private fun nextStep(result: TriageResult): String = when (result.decision) {
        TriageDecision.WORK -> "`ade` 라벨이 붙어 있으면 ADE가 작업을 시작하고, 없으면 저장소에 쓰기 권한이 있는 사람이 라벨을 붙일 때까지 기다립니다."
        TriageDecision.DUPLICATE -> "#${result.duplicateOf} 이슈와 같은 내용으로 판단했습니다. ADE는 이슈를 닫지 않습니다. 확인한 뒤 직접 닫아 주세요."
        TriageDecision.ALREADY_DONE, TriageDecision.OUT_OF_SCOPE, TriageDecision.QUESTION -> "ADE가 스스로 작업을 시작하거나 이슈를 닫지는 않습니다. 확인한 뒤 직접 닫거나 답변해 주세요."
        TriageDecision.NEEDS_INFO, TriageDecision.NEEDS_DECISION, TriageDecision.NEEDS_CRITERIA -> error("사람에게 물어야 하는 결과입니다: ${result.decision}")
    }

    companion object {
        // 분류하지 못한 이슈를 다시 분류하라는 답. 이슈의 내용을 정한 것은 아니다.
        const val RETRY = "다시 분류합니다."

        // 완료 조건을 묻는 말과, 초안을 승인하는 답.
        private const val WRITE_CRITERIA = "이슈의 완료 조건을 알려 주세요."
        private const val CONFIRM_CRITERIA = "아래의 완료 조건으로 작업할까요?"
        private const val APPROVE_CRITERIA = "초안을 완료 조건으로 승인합니다."
        private const val DRAFT_TITLE = "\n\n완료 조건 초안:\n\n"

        fun asksCriteria(asked: Inquiry): Boolean = asked.content.question == WRITE_CRITERIA || asked.content.question == CONFIRM_CRITERIA

        // 완료 조건의 초안을 승인했는지. 고칠 말을 덧붙였어도 승인이다.
        fun isApproval(asked: Inquiry): Boolean = asksCriteria(asked) && asked.answer?.option == 1

        private const val REGARDLESS = " 저장소에 쓰기 권한이 있는 사람이 `ade` 라벨을 붙였으면 이 판단과 상관없이 작업을 시작합니다."

        // 묻거나 답하기 전에 붙인 라벨로는 시작하지 않는다(AssignmentStarter).
        private const val RELABEL = " 그래도 ADE에 맡기려면 `ade` 라벨을 새로 붙여 주세요. 질문하거나 답변하기 전에 붙인 `ade` 라벨로는 작업을 시작하지 않습니다."

        private const val FOOTER = "<sub>AI가 이슈의 내용만 읽고 판단한 결과입니다. 이미 붙어 있던 종류와 등급 라벨은 변경하지 않습니다. 결과가 맞지 않으면 라벨을 직접 바꿔 주세요.</sub>"
    }
}
