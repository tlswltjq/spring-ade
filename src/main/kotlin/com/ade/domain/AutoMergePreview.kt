package com.ade.domain

// 지금의 규칙 그대로 '판정하고 병합'으로 바꾸면 열린 PR 하나가 어떻게 될지. 본 때의 것이라 바꾼 뒤에 달라질 수 있다.
class AutoMergeForecast(
    val task: Task,
    val pullRequest: PullRequest,
    val outlook: MergeOutlook,
    // 왜 그렇게 보는지. 사람이 읽는다.
    val reason: String,
)

enum class MergeOutlook {
    // 지금까지 본 규칙에 맞는다. 리뷰와 CI가 남아 있을 수 있어 병합된다는 뜻은 아니다.
    CANDIDATE,

    // 켜도 스스로 병합하지 않는다. 사람이 볼 것이 있다.
    HELD,

    // CI 같은 것이 끝나지 않았거나, 확인하지 못했다.
    UNKNOWN,
}
