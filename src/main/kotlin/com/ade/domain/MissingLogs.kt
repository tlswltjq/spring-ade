package com.ade.domain

import com.ade.ConditionalOnWorker
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.springframework.stereotype.Component

// CI가 실패했지만 로그가 없는 commit. 로그가 나중에 생길 수 있어 가끔 다시 본다. 1분마다 보면 그런 PR이 여럿일 때 GitHub의 호출 한도를 넘는다.
// 저장하지 않는다. 서버를 다시 켜면 한 번 더 볼 뿐이다.
@Component
@ConditionalOnWorker
class MissingLogs(
    private val clock: Clock,
) {
    private val checkedAt: MutableMap<Pair<TaskId, String>, Instant> = ConcurrentHashMap()

    fun add(taskId: TaskId, commit: String) {
        checkedAt[taskId to commit] = Instant.now(clock)
    }

    // 본 지 얼마 되지 않아 아직 다시 보지 않아도 된다.
    fun isRecent(taskId: TaskId, commit: String): Boolean {
        val now: Instant = Instant.now(clock)
        checkedAt.values.removeIf { !it.isAfter(now.minus(CHECK_AGAIN)) }
        return taskId to commit in checkedAt
    }

    companion object {
        private val CHECK_AGAIN: Duration = Duration.ofMinutes(10)
    }
}
