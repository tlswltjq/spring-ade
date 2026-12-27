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
    // 같은 이슈를 앞서 분석하며 묻고 받은 답. 먼저 답한 것부터다.
    val earlier: List<QuestionRecord> = emptyList(),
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
    // 사람이 먼저 정해야 하는 것. 없으면 비어 있다.
    val questions: List<Question>,
    // 바꿀 것이 없으면 비어 있다.
    val proposals: List<Proposal>,
) {
    // 답에 따라 작업이 통째로 달라져, 제안 없이 질문만 냈다.
    val asksOnly: Boolean get() = questions.isNotEmpty() && proposals.isEmpty()
}

// 이슈와 코드만으로는 정할 수 없어 사람에게 묻는 것.
class Question(
    val text: String,
    val options: List<String>,
    // 추천하는 선택지. 1부터 센다.
    val recommended: Int,
    // 추천하는 이유.
    val reason: String,
)

// 작업 하나로 맡기자는 제안.
class Proposal(
    // 작업의 범위. 이슈 전체를 작업 하나로 맡기자는 것이면 없다.
    val scope: String?,
    val instruction: String,
    val reason: String,
    // 제안의 근거로 읽은 파일.
    val evidenceFiles: List<String>,
    // 이 작업보다 먼저 병합되어야 하는 제안의 번호. 언제나 자기보다 앞의 번호라 서로를 기다리는 일이 없다. 기다릴 것이 없으면 null이다.
    val after: Int?,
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
