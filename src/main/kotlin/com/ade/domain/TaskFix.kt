package com.ade.domain

import java.time.Instant

// CI가 실패한 PR을 고치는 일. 새 작업을 만들지 않고 PR을 연 작업이 다시 한다.
class TaskFix(
    val taskId: TaskId,
    // 이 작업의 몇 번째 고치기인지. 1부터 센다.
    val number: Int,
    // CI가 실패한 commit. PR의 마지막 commit이 이것일 때만 고친다.
    val headCommit: String,
    // 실패한 job의 이름. 여럿이면 쉼표로 잇는다.
    val failedJobs: String,
    // 실패한 job의 로그 끝부분.
    val failureLog: String,
    val createdAt: Instant,
    // 아직 끝나지 않았거나, 작업이 FAILED나 CANCELED로 끝났으면 없다.
    val result: FixResult?,
    val finishedAt: Instant?,
)

enum class FixResult {
    // 고친 commit을 PR에 더했다.
    PUSHED,
    // agent가 고칠 것이 없다고 보았다. 예: 가끔 실패하는 테스트였다.
    NO_CHANGES,
    // 고치기 전에 PR이 끝났거나, 사람이 commit을 더했다.
    DROPPED,
}

// 설정 ade.worker에서 만든다(AdeConfiguration).
class FixPolicy(
    // PR 하나에서 CI 실패를 스스로 고치는 횟수. 그 뒤에는 사람을 기다린다. 0이면 고치지 않는다.
    val maxFixes: Int,
) {
    init {
        require(maxFixes >= 0) { "ade.worker.max-fixes는 0 이상이어야 합니다." }
    }
}

// PR이 끝났거나 PR의 마지막 commit이 바뀌어, 하려던 고치기가 필요 없어졌다. reason은 시도의 이유로 남는다.
class FixDroppedException(val reason: String) : RuntimeException(reason)
