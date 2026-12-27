package com.ade.domain

// 분석의 목록에서 볼 것.
class AnalysisFilter(
    // 사람이 정할 것이 남은 것만 본다. 맡길지 버릴지 정하지 않은 제안이 있거나, 제안 없이 질문만 내고 답을 기다리는 분석이다.
    val undecidedOnly: Boolean,
    // 0부터 센다.
    val page: Int,
    // 이 프로젝트의 것만 본다. 없으면 볼 수 있는 모든 것이다.
    val projectId: ProjectId? = null,
) {
    init {
        require(page >= 0) { "page는 0 이상이어야 합니다." }
    }
}

class AnalysisBoard(
    // 거른 프로젝트.
    val project: Project?,
    // 그 프로젝트(없으면 볼 수 있는 모든 것)에서 사람이 정할 것이 남은 분석의 수.
    val undecided: Int,
    // 조건에 맞는 분석의 한 쪽. 새로 맡긴 것부터다.
    val analyses: List<AnalysisEntry>,
    val hasNext: Boolean,
    // 정할 것만 보거나 뒤의 쪽을 보느라 비었어도, 그 프로젝트에(없으면 볼 수 있는 것 가운데) 분석이 있는지.
    val hasAny: Boolean,
    // 분석이 하나도 없어, 어떻게 시작하는지 알려야 할 때만 있다.
    val start: AnalysisStart?,
) {
    companion object {
        const val PAGE_SIZE = 50
    }
}

// 첫 분석을 맡기는 데 필요한 것.
class AnalysisStart(
    val readiness: WorkReadiness,
    // 보관하지 않은 프로젝트. 한 프로젝트의 목록이면 그것이다. 프로젝트가 없는 서버(ade.mode=local)면 null이다.
    val projects: List<Project>?,
)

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
    // 제안 없이 질문만 낸 분석이 아니면 없다.
    val answerState: AnswerState?,
)
