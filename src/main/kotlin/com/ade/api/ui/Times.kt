package com.ade.api.ui

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// 화면에 보여 줄 시각. 화면을 그리는 때를 기준으로 하고, 보는 사람이 같은 컴퓨터에 있으므로 이 컴퓨터의 time zone을 쓴다.
class Times(
    clock: Clock,
) {
    val now: Instant = Instant.now(clock)

    // 예: 3분 전, 2시간 뒤. 1분이 안 되면 방금이나 곧이고, 하루가 넘으면 날로 센다.
    fun moment(at: Instant): Moment {
        val distance: Duration = Duration.between(at, now).abs()
        val past: Boolean = at <= now
        val text: String = if (distance < Duration.ofMinutes(1)) (if (past) "방금" else "곧") else "${rough(distance)} ${if (past) "전" else "뒤"}"
        return Moment(text, FULL.format(at.atZone(ZoneId.systemDefault())))
    }

    // moment와 같되 1분이 안 되면 초로 센다. 예: 20초 전.
    fun ago(at: Instant): Moment {
        val seconds: Long = Duration.between(at, now).toSeconds()
        return if (seconds in 1..59) Moment("${seconds}초 전", FULL.format(at.atZone(ZoneId.systemDefault()))) else moment(at)
    }

    // 무엇을 한 지 얼마나 됐는지. 예: "실패한 지"를 넘기면 "실패한 지 5시간".
    fun since(what: String, at: Instant): Moment {
        val passed: Duration = Duration.between(at, now)
        return Moment("$what ${if (passed < Duration.ofMinutes(1)) "1분 미만" else rough(passed)}", FULL.format(at.atZone(ZoneId.systemDefault())))
    }

    fun isAhead(at: Instant): Boolean = at > now

    // 예: 2027-01-31
    fun date(at: Instant): String = at.atZone(ZoneId.systemDefault()).toLocalDate().toString()

    // 시작한 때부터 끝난 때까지. 아직 끝나지 않았으면 지금까지다.
    fun took(startedAt: Instant, finishedAt: Instant?): String {
        val duration: Duration = Duration.between(startedAt, finishedAt ?: now)
        return if (duration < Duration.ofMinutes(1)) "${maxOf(duration.toSeconds(), 0)}초" else rough(duration)
    }

    companion object {
        private val FULL: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        private fun rough(duration: Duration): String = when {
            duration < Duration.ofHours(1) -> "${duration.toMinutes()}분"
            duration < Duration.ofDays(1) -> "${duration.toHours()}시간"
            else -> "${duration.toDays()}일"
        }
    }
}

// full은 마우스를 올리면 보인다.
class Moment(
    val text: String,
    val full: String,
) {
    // 문장 안에서 쓴다. 예: 3분 전에, 2시간 뒤에, 방금, 곧.
    val adverb: String get() = if (text.endsWith("전") || text.endsWith("뒤")) "${text}에" else text
}
