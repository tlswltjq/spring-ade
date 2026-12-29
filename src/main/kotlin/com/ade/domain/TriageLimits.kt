package com.ade.domain

// 이슈 분류의 상한. 설정 ade.triage에서 만든다(AdeConfiguration).
class TriageLimits(
    // 프로젝트 하나에서 24시간 동안 분류하는 이슈의 수. 외부인이 이슈를 많이 등록해도 비용이 이보다 늘지 않는다.
    val perDay: Int,
) {
    init {
        require(perDay > 0) { "ade.triage.per-day는 1 이상이어야 합니다." }
    }
}
