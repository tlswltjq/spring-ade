package com.ade.domain

// 에이전트 하나를 지금 어디에서 쓰는지. 고치면 어디까지 미치는지 보여 줄 때 쓴다.
class AgentReach(
    // 맡는 일이 있는 저장소마다 하나.
    val repositories: List<RepositoryDuties>,
    // 이 에이전트를 fallback으로 적은 에이전트의 이름.
    val fallbackOf: List<String>,
    // Goal을 이슈로 나눈다(GoalPlannerRegistrar).
    val plansGoals: Boolean,
    // 시작할 때 이 에이전트의 마지막 버전을 쓸, 기다리는 작업과 분석의 수. 자원이 없어 다른 에이전트가 이어 맡을 수는 있다.
    val queuedTasks: Int,
    val queuedAnalyses: Int,
) {
    val isUsed: Boolean get() = repositories.isNotEmpty() || fallbackOf.isNotEmpty() || plansGoals
}

// 저장소 하나에서 한 에이전트가 맡는 일.
class RepositoryDuties(
    val repository: RepositoryRef,
    val duties: List<RepositoryDuty>,
)

// 저장소의 설정이 에이전트를 가리키는 자리. 서버의 기본 에이전트를 따르는 것도 든다.
enum class RepositoryDuty {
    // 이슈를 고쳐 PR을 연다.
    TASK,

    // 이슈의 댓글로 시작한 분석을 맡는다.
    ANALYSIS,

    // 켜 둔 자동 병합이 병합하기 전에 리뷰를 맡긴다.
    MERGE_REVIEW,
}
