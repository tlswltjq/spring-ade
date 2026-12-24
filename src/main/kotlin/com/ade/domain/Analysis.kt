package com.ade.domain

// 이슈를 분석하는 모델이 쓸 수 있는 도구의 이름. 에이전트를 등록할 때도 보므로, 도구를 실행하는 AnalysisTools와 따로 둔다.
object AnalysisToolNames {
    const val LIST_FILES = "list_files"
    const val READ_FILE = "read_file"
    const val SEARCH_TEXT = "search_text"
    const val READ_ISSUE = "read_issue"

    val ALL: List<String> = listOf(LIST_FILES, READ_FILE, SEARCH_TEXT, READ_ISSUE)
}

// 이슈 하나를 읽고 작업으로 나누는 일.
class AnalysisJob(
    val repository: TargetRepository,
    val issueNumber: Int,
    val assignment: AgentAssignment,
    // 취소를 받았는지. 모델을 부르거나 도구를 실행하기 전마다 본다.
    val canceled: () -> Boolean = { false },
)

class AnalysisResult(
    // 실패했으면 없다.
    val plan: Plan?,
    // plan이 없을 때의 이유.
    val failureReason: String?,
    // 읽은 commit. 저장소를 받기 전에 실패했으면 없다.
    val commit: String?,
    val modelCalls: Int,
    val toolCalls: Int,
    // 모델을 부르기 전에 실패했으면 없다.
    val usage: AgentUsage?,
)

// 모델이 낸 결과.
class Plan(
    // 이슈를 어떻게 이해했고 왜 이렇게 나눴는지.
    val summary: String,
    // 바꿀 것이 없으면 비어 있다.
    val proposals: List<Proposal>,
)

// 작업 하나로 맡기자는 제안.
class Proposal(
    // 작업의 범위. 이슈 전체를 작업 하나로 맡기자는 것이면 없다.
    val scope: String?,
    val instruction: String,
    val reason: String,
    // 제안의 근거로 읽은 파일.
    val evidenceFiles: List<String>,
)

// 분석 하나에서 쓸 수 있는 양. 설정 ade.analysis에서 만든다(AdeConfiguration). 시간과 금액의 상한은 에이전트에 있다.
class AnalysisLimits(
    val modelCalls: Int,
    val toolCalls: Int,
) {
    init {
        require(modelCalls > 0 && toolCalls > 0) { "ade.analysis의 상한은 0보다 커야 합니다." }
    }
}
