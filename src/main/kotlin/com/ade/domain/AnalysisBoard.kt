package com.ade.domain

// 분석의 목록에서 볼 것.
class AnalysisFilter(
    // 맡길지 버릴지 아직 정하지 않은 제안이 있는 것만 본다.
    val undecidedOnly: Boolean,
    // 0부터 센다.
    val page: Int,
) {
    init {
        require(page >= 0) { "page는 0 이상이어야 합니다." }
    }
}

class AnalysisBoard(
    // 정하지 않은 제안이 있는 분석의 수. 거르지 않고 센 것이다.
    val undecided: Int,
    // 조건에 맞는 분석의 한 쪽. 새로 맡긴 것부터다.
    val analyses: List<AnalysisEntry>,
    val hasNext: Boolean,
) {
    companion object {
        const val PAGE_SIZE = 50
    }
}

// 목록에 보여 줄 분석 하나.
class AnalysisEntry(
    val analysis: Analysis,
    val summary: String?,
    val failureReason: String?,
    val proposals: Int,
    // 그 가운데 아직 정하지 않은 것.
    val undecided: Int,
    // 답하지 않은 질문의 수.
    val unanswered: Int,
)
