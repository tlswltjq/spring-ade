package com.ade.domain

import java.time.Instant

// agent가 도구를 한 번 쓴 것. target은 agent의 출력에서 읽은 그대로라, 저장하거나 보여 주기 전에 다듬는다(ActivityTrail).
class AgentAction(
    val kind: ActionKind,
    // 파일의 경로(작업 공간 안이면 상대 경로), 찾은 말, 명령. OTHER면 도구의 이름이다. 알 수 없으면 없다.
    val target: String?,
)

enum class ActionKind {
    READ,
    EDIT,
    WRITE,
    SEARCH,
    COMMAND,
    OTHER,
}

// 실행 중인 시도의 agent가 마지막으로 한 일.
class AttemptActivity(
    val kind: ActionKind,
    // 비밀 값을 가린 한 줄이다. 그래도 agent가 적은 글이다.
    val target: String?,
    // 이 시도에서 지금까지 한 일의 수.
    val count: Int,
    // 그 일을 시작한 때.
    val at: Instant,
)

// 글자 하나(surrogate pair)의 가운데를 자르지 않는다. 자르면 DB에 "?"로 남아 저장한 것과 견줄 수 없다.
fun String.cutTo(limit: Int): String = take(limit).dropLastWhile { it.isHighSurrogate() }

// limit보다 길면 거기서 자르고 "…"를 붙인다. 글자 하나(surrogate pair)의 가운데를 자르지 않는다.
fun String.shorten(limit: Int): String = if (length <= limit) this else take(limit).dropLastWhile { it.isHighSurrogate() } + "…"
