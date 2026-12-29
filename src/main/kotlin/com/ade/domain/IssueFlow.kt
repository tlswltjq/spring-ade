package com.ade.domain

// 이슈 자동 처리 화면에 필요한 값.
class IssueFlow(
    val project: Project,
    val policy: IssueFlowPolicy,
    // 지금 분류할 수 없는 이유. 분류할 수 있으면 null이다.
    val obstacle: IssueFlowObstacle?,
    // 분류했거나 `ade` 라벨로 맡긴 이슈. 최근에 등록한 이슈부터 MAX_RECENT개까지.
    val recent: List<TriagedIssue>,
    // 최근 24시간에 분류를 시작한 이슈의 수와 그 상한.
    val startedLastDay: Int,
    val perDay: Int,
) {
    companion object {
        const val MAX_RECENT = 50
    }
}

class TriagedIssue(
    val number: Int,
    // 분류한 적이 없으면 null이다. 설정을 켜기 전에 등록한 이슈도 `ade` 라벨로 맡길 수 있다.
    val triage: IssueTriage?,
    // 아직 읽지 않았으면 null이다.
    val title: String?,
    // `ade` 라벨로 마지막에 맡긴 결과. 맡긴 적이 없으면 null이다.
    val assignment: IssueAssignment?,
    // `ade` 라벨로 마지막에 시작한 작업. 그 뒤에 붙인 라벨은 거절했을 수 있다.
    val task: TaskId?,
    // 분류하다가 물어 답을 기다리는 질문. 없으면 null이다.
    val question: InquiryId? = null,
)

// 이슈를 분류할 수 없는 이유. 분류는 코드를 작성하는 에이전트의 모델과 자원으로 실행한다.
class IssueFlowObstacle(
    val kind: Kind,
    // 코드를 작성하는 에이전트의 이름. 정하지 않았으면 null이다.
    val agent: String?,
) {
    enum class Kind {
        // 코드를 작성하는 에이전트를 등록하지 않았다.
        NO_AGENT,

        // Claude Code로 실행하는 에이전트가 아니다.
        NOT_CLAUDE_CODE,

        // 그 에이전트가 쓸 구독이나 API key가 서버의 설정에 없거나 예산이 부족하다.
        NO_RESOURCE,
    }

    // 화면과 API의 응답에 그대로 보여 준다.
    val reason: String
        get() = when (kind) {
            Kind.NO_AGENT -> "이슈를 분류하려면 코드를 작성하는 에이전트${agent?.let { "($it)" }.orEmpty()}를 먼저 등록해야 합니다."
            Kind.NOT_CLAUDE_CODE -> "이슈 분류는 Claude Code로 실행합니다. 이 프로젝트의 작업 에이전트($agent)는 Claude Code를 사용하지 않으므로, 프로젝트 설정에서 Claude Code 에이전트를 선택해 주세요."
            Kind.NO_RESOURCE -> "서버의 설정(ade.resources)에 Claude 구독이나 API key가 없거나 예산이 부족해 이슈를 분류할 수 없습니다."
        }
}
