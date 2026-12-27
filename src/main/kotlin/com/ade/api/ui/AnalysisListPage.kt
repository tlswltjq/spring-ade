package com.ade.api.ui

import com.ade.domain.AnalysisBoard
import com.ade.domain.AnalysisEntry
import com.ade.domain.AnalysisFilter
import com.ade.domain.AnswerState

// 이슈 분석의 목록에 보여 줄 것. 화면은 여기의 글을 그대로 쓴다.
class AnalysisListPage(
    val undecidedOnly: Boolean,
    // 사람이 정할 것이 남은 분석의 수.
    val undecided: Int,
    val analyses: List<AnalysisRow>,
    // 없으면 처음이거나 마지막 쪽이다.
    val previousHref: String?,
    val nextHref: String?,
) {
    companion object {
        fun of(board: AnalysisBoard, filter: AnalysisFilter, times: Times) = AnalysisListPage(
            undecidedOnly = filter.undecidedOnly,
            undecided = board.undecided,
            analyses = board.analyses.map { AnalysisRow.of(it, times) },
            previousHref = if (filter.page > 0) href(filter.undecidedOnly, filter.page) else null,
            nextHref = if (board.hasNext) href(filter.undecidedOnly, filter.page + 2) else null,
        )

        // page는 1부터 센다.
        private fun href(undecidedOnly: Boolean, page: Int): String =
            "/ui/analyses" + listOfNotNull("undecided=true".takeIf { undecidedOnly }, "page=$page".takeIf { page > 1 }).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
    }
}

class AnalysisRow(
    val id: String,
    val repo: String,
    val issue: Int,
    val badge: Badge,
    // 요약이나 실패한 이유의 첫 줄.
    val line: String?,
    // 사람이 할 일. 예: 제안 3개 가운데 2개가 남음, 답할 질문 1개.
    val note: String?,
    val agent: String,
    val submitted: Moment,
) {
    companion object {
        fun of(entry: AnalysisEntry, times: Times): AnalysisRow = with(entry.analysis) {
            AnalysisRow(
                id = id.value,
                repo = repo,
                issue = issueNumber,
                badge = Badge.of(status, entry.proposals, entry.undecided, entry.answerState),
                line = (entry.summary ?: entry.failureReason)?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim(),
                note = when {
                    cancelRequested -> "Canceling"
                    entry.undecided > 0 -> "제안 ${entry.proposals}개 가운데 ${entry.undecided}개가 남음${if (entry.unanswered > 0) ", 답할 질문 ${entry.unanswered}개" else ""}"
                    entry.answerState == AnswerState.WAITING && entry.unanswered > 0 -> "답할 질문 ${entry.unanswered}개. 답하면 이어서 분석합니다."
                    entry.answerState == AnswerState.WAITING -> "답은 적었지만 아직 다시 분석하지 않았습니다."
                    else -> null
                },
                agent = agentName,
                submitted = times.moment(createdAt),
            )
        }
    }
}
