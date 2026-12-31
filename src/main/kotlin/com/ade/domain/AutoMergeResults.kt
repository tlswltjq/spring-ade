package com.ade.domain

// 자동 병합이 한 일. 사람이 읽지 않고 들어간 코드를 나중에 모아 보고, 얼마나 맡길 수 있었는지 센다.
class AutoMergeResults(
    val counts: AutoMergeCounts,
    // 사람을 기다리는 열린 PR. 넘긴 지 오래된 것부터다.
    val held: List<AutoMergeRecord>,
    // 스스로 병합한 것. 새 것부터다.
    val merged: List<AutoMergeRecord>,
)

// 리뷰를 맡긴 동안 살펴본 PR만 센다. outside 말고는 ADE가 연 PR이다.
class AutoMergeCounts(
    // 병합된 PR. 사람이 병합한 것도 든다.
    val merged: Int,
    // 그 가운데 스스로 병합한 것.
    val mergedByServer: Int,
    // 스스로 병합한 뒤 기준 branch의 CI가 통과한 것, 실패한 것, 알 수 없는 것. 나머지는 아직 보고 있다.
    val passedAfter: Int,
    val failedAfter: Int,
    val unknownAfter: Int,
    // 밖에서 연 PR 가운데 ADE가 병합한 것. 최종 결정권자의 답을 받은 것도 든다.
    val outside: Int,
) {
    // 백분율. 병합된 것이 없으면 없다.
    val share: Int? get() = if (merged == 0) null else mergedByServer * 100 / merged
}

class AutoMergeRecord(
    val task: Task,
    val pullRequest: PullRequest,
    val state: AutoMergeState,
    // 리뷰한 에이전트가 쓴 글. 무엇이 달라졌는지가 들어 있다. 리뷰하기 전에 넘겼으면 없다.
    val report: String?,
)
