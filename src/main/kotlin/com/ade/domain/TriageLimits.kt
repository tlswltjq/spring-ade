package com.ade.domain

// 이슈 분류의 상한. 공개 저장소에는 누구나 이슈를 등록할 수 있어, 많이 등록해도 비용이 한없이 늘지 않게 한다. 설정 ade.triage에서 만든다(AdeConfiguration).
class TriageLimits(
    // 프로젝트마다 24시간 동안 분류를 시작하는 이슈의 수.
    val perDay: Int,
) {
    init {
        require(perDay > 0) { "ade.triage.per-day는 1 이상이어야 합니다." }
    }

    // 그 가운데 저장소에 권한이 없는 사람이 등록한 이슈에 쓸 수 있는 수. 절반이다.
    val outsidePerDay: Int get() = (perDay + 1) / 2
}
