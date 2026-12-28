package com.ade.domain

// 다음으로 가려면 누가 움직여야 하는지.
enum class Mover {
    // 보는 사람이 정하거나 답하거나 검토한다.
    PERSON,

    // 가만히 두면 ADE가 이어서 한다.
    ADE,

    // 밖에서 연 PR을 올린 쪽이 고쳐야 한다. ADE를 보는 사람이 아닐 수 있다.
    AUTHOR,

    // 다른 작업이나 목표가 먼저 풀려야 한다. 사람이 풀 것이면 그쪽이 PERSON이다.
    PRIOR,

    // 프로젝트가 일을 맡지 않는다. 프로젝트를 풀면 움직인다.
    PROJECT,

    // 더 할 것이 없다.
    NONE,
}

// 작업 하나가 지금 누구 차례인지. 세는 것, 할 일, 목록, 작업 상세가 모두 이것을 읽는다. 어느 것인지는 DB에서 정한다(TurnSql).
enum class Turn(val mover: Mover) {
    // 물은 것에 답한다.
    ANSWER(Mover.PERSON),

    // 실패했다. 다시 맡기거나 그만둔다.
    RETRY(Mover.PERSON),

    // 취소했거나 PR이 닫혔는데 이것을 기다리는 작업이 있다. 기다리는 쪽은 STUCK이다.
    BLOCKS(Mover.PERSON),

    // 바꾼 것 없이 끝났는데 바꿀 것이 없었는지 확인하지 못했고, 이것을 기다리는 작업이 있다. 보고 끝난 것으로 하면 이어 간다.
    CONFIRM(Mover.PERSON),

    // 맡을 에이전트가 등록되어 있지 않아 시작하지 못한다. 등록하거나 취소한다.
    AGENT(Mover.PERSON),

    // 열린 PR이 기준 branch와 충돌했고 ADE가 스스로 풀지 않는다.
    CONFLICT(Mover.PERSON),

    // 열린 PR의 CI가 실패했거나 멈췄다.
    CI(Mover.PERSON),

    // 자동 병합이 기준 branch의 CI가 고쳐지기를 기다린다.
    BASE(Mover.PERSON),

    // 자동 병합이 이 PR만 사람에게 넘겼다.
    HELD(Mover.PERSON),

    // 스스로 병합하려는 PR인데 한동안 GitHub에서 읽지 못했다.
    UNREAD(Mover.PERSON),

    // 검토하고 병합할 PR이다.
    REVIEW(Mover.PERSON),

    // 병합한 뒤 기준 branch의 CI가 실패했다. 고쳐지거나 지켜보기를 그만두면 ENDED다.
    BROKEN(Mover.PERSON),

    // 실행하거나 검증하거나 PR을 여는 중이다.
    WORK(Mover.ADE),

    // PR의 CI가 끝나기를 기다린다.
    CHECK(Mover.ADE),

    // ADE가 병합할 PR이다.
    MERGE(Mover.ADE),

    // 멈췄지만 목표가 다시 시키거나 사람에게 묻는다.
    GOAL(Mover.ADE),

    // 실행할 차례를 기다린다. 자원이나 디스크를 기다리는 것도 든다.
    QUEUE(Mover.ADE),

    // 밖에서 연 PR에 고칠 것이 있어, 올린 쪽이 push하기를 기다린다.
    AUTHOR(Mover.AUTHOR),

    // 앞의 작업이 끝나면 시작한다.
    AFTER(Mover.PRIOR),

    // 앞의 작업이 멈춰 시작하지 못한다. 할 일은 그 작업에 있다.
    STUCK(Mover.PRIOR),

    // 속한 목표가 상한에 닿아 답을 기다리거나 끝났다.
    LIMIT(Mover.PRIOR),

    PAUSED(Mover.PROJECT),
    ENDED(Mover.NONE),
    ;

    // 다시 시작할 때까지 기다린다. ADE가 지금 하고 있는 것과 따로 센다.
    val isWaiting: Boolean get() = this == QUEUE || mover == Mover.PRIOR || mover == Mover.PROJECT || mover == Mover.AUTHOR

    val isWorking: Boolean get() = mover == Mover.ADE && !isWaiting

    companion object {
        val TASKS: List<Turn> = listOf(RETRY, BLOCKS, CONFIRM, AGENT)

        // 사람이 PR을 볼 차례.
        val REVIEWS: List<Turn> = entries.filter { it.mover == Mover.PERSON } - TASKS - ANSWER
    }
}

class TaskTurn(
    val turn: Turn,
    // 이 작업이 멈춰 시작하지 못하는 작업의 수. 그 뒤에 이어진 것까지 센다. 같은 목표의 것은 목표가 정리하므로 세지 않는다.
    val blocking: Int,
    // 멈춘 작업을 지금 다시 맡길 수 있는 프로젝트인지. 막혔거나 아직 시작하지 않은 프로젝트면 다시 맡겨도 거절된다(TaskRetrier).
    val writable: Boolean,
)
