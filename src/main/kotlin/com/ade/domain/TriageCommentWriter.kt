package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// 분류한 결과를 알리는 이슈 댓글을 쓴다.
@Component
@ConditionalOnAppMode
class TriageCommentWriter {
    fun classified(result: TriageResult): String = buildString {
        appendLine("${TriageResult.REPORT_TITLE} ${result.decision.label}\n")
        // 줄의 첫머리에 두지 않는다. 제목이나 목록처럼 보이는 글로 시작할 수 있다.
        appendLine("판단 이유: ${result.reason}\n")
        appendLine("- 종류: `${result.kind.text}`")
        appendLine("- 등급: ${result.grade.description}\n")
        appendLine(nextStep(result) + if (result.decision == TriageDecision.WORK) "" else " 저장소에 쓰기 권한이 있는 사람이 `ade` 라벨을 붙였으면 이 판단과 상관없이 작업을 시작합니다.")
        append("\n$FOOTER")
    }

    // 이유는 ADE의 화면에만 보여 준다. 모델의 API가 보낸 오류에는 공개하면 안 되는 값이 있을 수 있다.
    fun failed(): String =
        "### 이슈를 분류하지 못했습니다\n\n자세한 이유는 ADE의 '이슈 자동 처리' 화면에 있습니다. 더는 자동으로 분류하지 않으니 종류와 등급 라벨을 직접 붙여 주세요."

    private fun nextStep(result: TriageResult): String = when (result.decision) {
        TriageDecision.WORK -> "`ade` 라벨이 붙어 있으면 ADE가 작업을 시작하고, 없으면 저장소에 쓰기 권한이 있는 사람이 라벨을 붙일 때까지 기다립니다."
        TriageDecision.DUPLICATE -> "#${result.duplicateOf} 이슈와 같은 내용으로 판단했습니다. ADE는 이슈를 닫지 않습니다. 확인한 뒤 직접 닫아 주세요."
        TriageDecision.ALREADY_DONE, TriageDecision.OUT_OF_SCOPE, TriageDecision.QUESTION -> "ADE가 스스로 작업을 시작하거나 이슈를 닫지는 않습니다. 확인한 뒤 직접 닫거나 답변해 주세요."
        TriageDecision.NEEDS_INFO -> "작업하기에는 내용이 부족하다고 판단했습니다. 위의 내용을 댓글로 알려 주세요."
        TriageDecision.NEEDS_DECISION -> "작업하기 전에 방향을 정해야 하는 이슈로 판단했습니다. 프로젝트 담당자의 결정이 필요합니다."
    }

    companion object {
        private const val FOOTER = "<sub>AI가 이슈의 내용만 읽고 판단한 결과입니다. 이미 붙어 있던 종류와 등급 라벨은 변경하지 않습니다. 결과가 맞지 않으면 라벨을 직접 바꿔 주세요.</sub>"
    }
}
