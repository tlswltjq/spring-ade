package com.ade.domain

import com.ade.ConditionalOnAppMode
import org.springframework.stereotype.Component

// `ade` 라벨이 붙은 이슈의 작업을 시작했거나 시작하지 않았다고 알리는 댓글을 쓴다. 이유는 화면에도 그대로 보여 준다.
@Component
@ConditionalOnAppMode
class AssignmentCommentWriter {
    // isNew가 아니면 이미 진행 중이던 작업이다.
    fun started(task: Task, label: AdeLabel, grade: MergeGrade?, isApproved: Boolean, isNew: Boolean): String = buildString {
        appendLine("### ADE가 작업을 시작합니다\n")
        appendLine(
            when {
                !isNew -> "이 이슈에서 이미 진행 중인 작업이 있어, 새로 만들지 않고 그 작업을 계속합니다."
                label.by == null -> "작은 이슈(${grade?.name})로 분류되어 자동으로 시작합니다."
                else -> "`${label.by}`님이 `ade` 라벨을 붙여 작업을 접수했습니다."
            } + " 작업이 끝나면 이 이슈에 결과를 남기겠습니다. (작업 `${task.id.value}`)",
        )
        if (isApproved) appendLine("\n저장소에 쓰기 권한이 없는 분이 등록한 이슈라, 라벨을 붙인 시점의 제목과 본문으로 작업합니다. 그 뒤에 수정한 내용은 반영하지 않습니다.")
        append("\nPR을 열기 전에 중단하려면 `ade` 라벨을 떼거나, 담당자를 지정하거나, 이슈를 닫아 주세요.")
    }

    fun refused(reason: String): String = "### 작업을 시작하지 않았습니다\n\n$reason"

    fun notWriter(login: String): String = "`$login`님에게는 이 저장소의 쓰기 권한이 없어 `ade` 라벨을 승인으로 볼 수 없습니다. 쓰기 권한이 있는 사람이 이슈를 확인한 뒤 $RELABEL"

    fun overlapping(overlaps: List<WorkOverlap>): String = "이 이슈에 이미 맡긴 작업이 있습니다: ${overlaps.take(MAX_SHOWN).joinToString { describe(it) }}. ${overlaps.map { todo(it) }.distinct().joinToString(" ")} 그 뒤에 $RELABEL"

    private fun describe(overlap: WorkOverlap): String = when (overlap.kind) {
        OverlapKind.PULL_REQUEST -> "열린 PR #${overlap.pullRequestNumber}"
        OverlapKind.MERGED -> "병합된 PR #${overlap.pullRequestNumber}"
        OverlapKind.TASK -> "완료되지 않은 작업 `${overlap.id}`"
        OverlapKind.ANALYSIS -> "진행 중인 분석 `${overlap.id}`"
        OverlapKind.PROPOSALS -> "처리하지 않은 제안이 있는 분석 `${overlap.id}`"
        OverlapKind.QUESTIONS -> "답변을 기다리는 분석 `${overlap.id}`"
    }

    private fun todo(overlap: WorkOverlap): String = when (overlap.kind) {
        OverlapKind.PULL_REQUEST, OverlapKind.MERGED -> "PR을 병합하거나 닫아 주세요."
        OverlapKind.TASK, OverlapKind.ANALYSIS -> "완료되기를 기다리거나 ADE 화면에서 취소해 주세요."
        OverlapKind.PROPOSALS, OverlapKind.QUESTIONS -> "ADE 화면에서 제안을 수락하거나 제외해 주세요."
    }

    companion object {
        // 댓글과 table의 길이를 넘지 않게 한다.
        private const val MAX_SHOWN = 3

        private const val RELABEL = "`ade` 라벨을 뗐다가 다시 붙여 주세요."

        const val NOT_SMALL = "ADE가 라벨을 붙인 뒤에 이슈의 등급이 T1, T2가 아닌 것으로 바뀌어 자동으로 시작하지 않습니다. 이 이슈를 ADE에 맡기려면 $RELABEL"
        const val NO_CRITERIA = "ADE가 라벨을 붙인 뒤에 이슈의 등급이 T2로 바뀌었지만 완료 조건이 없어 자동으로 시작하지 않습니다. 완료 조건을 댓글로 적은 뒤 $RELABEL"
        const val NOT_WORK = "`ade` 라벨을 붙인 뒤에 남긴 질문까지 반영해 분류한 결과가 '작업 필요'가 아닙니다. 그래도 이 이슈를 ADE에 맡기려면 $RELABEL"
        const val NOT_CLASSIFIED = "`ade` 라벨을 붙인 뒤에 남긴 질문의 답변을 반영해 분류하지 못했습니다. 이 이슈를 ADE에 맡기려면 $RELABEL"
        const val ALREADY_DONE = "ADE가 라벨을 붙인 뒤에 다른 방법으로 맡긴 작업이 이미 끝나 자동으로 시작하지 않습니다. 이 이슈를 다시 맡기려면 $RELABEL"
        const val EDITED = "`ade` 라벨을 붙인 뒤에 이슈의 제목이나 본문이 수정되어, 라벨을 붙인 분이 확인한 내용인지 알 수 없습니다. 지금 내용을 확인한 뒤 $RELABEL"
        const val GOAL = "ADE가 여러 이슈로 나누어 진행 중인 목표입니다. 목표가 이미 진행되고 있으므로 이 이슈에서 작업을 따로 시작하지 않습니다."
        const val GOAL_PART = "진행 중인 목표에서 나눈 이슈입니다. 순서가 되면 목표가 작업을 시작하므로 따로 시작하지 않습니다."
        const val FIXING = "이 이슈에서 연 PR을 수정하고 있습니다. PR을 병합하거나 닫은 뒤 $RELABEL"
        const val ANOTHER_ACTIVE = "이 이슈에서 다른 지시로 접수한 작업이 진행 중입니다. 완료하거나 취소한 뒤 $RELABEL"
        const val AUTHOR_NOT_WRITER = "ADE가 라벨을 붙인 뒤에 이슈를 등록한 분의 쓰기 권한이 없어져 자동으로 시작하지 않습니다. 이 이슈를 ADE에 맡기려면 내용을 확인한 뒤 $RELABEL"

        private const val CONTINUES = "이 이슈의 작업이 이미 진행 중이라, 지금의 제목과 본문으로 새로 시작하지 않고 그 작업을 계속합니다."
        const val TEXT_CHANGED = "$CONTINUES 지금 내용으로 다시 작업하려면 `ade` 라벨을 떼고, 작업을 취소했다는 댓글이 달린 뒤에 다시 붙여 주세요."

        // 라벨로 시작한 작업이 아니거나 사람이 다시 시도해, 라벨을 떼도 취소하지 않는 작업이다.
        const val TEXT_CHANGED_UNHELD = "$CONTINUES 지금 내용으로 다시 작업하려면 ADE 화면에서 작업을 취소하거나 작업이 끝나기를 기다린 뒤 $RELABEL"
        const val NO_AGENT = "작업을 실행할 에이전트가 ADE에 등록되어 있지 않습니다. 에이전트를 등록한 뒤 $RELABEL"
        const val UNFIT_AGENT = "작업 에이전트가 코드를 수정할 수 없습니다. ADE 화면에서 에이전트의 역할과 도구를 확인한 뒤 $RELABEL"
    }
}
