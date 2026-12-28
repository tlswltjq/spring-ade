package com.ade.domain

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory

// 시도 하나에서 agent가 한 일을 받아 마지막 것만 가끔 적는다. 다 쓰면 닫는다.
// 적지 못해도 실행은 그대로 한다. 못 적은 것은 다음 차례에 다시 적는다.
class ActivityTrail(
    private val attempt: AttemptId,
    private val secrets: ServerSecrets,
    private val clock: Clock,
    // 아무리 자주 일해도 이만큼은 쉬고 적는다.
    interval: Duration,
    private val save: (AttemptActivity) -> Unit,
) : AutoCloseable {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // agent의 출력을 읽는 thread가 바꾸고, 적는 thread가 읽는다.
    @Volatile
    private var last: Acted? = null

    // 아래의 둘은 적는 thread만 쓴다.
    private var saved: Acted? = null
    private var failed = false

    private val writer = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("agent-activity").factory())

    init {
        // 새로 한 일이 없으면 아무것도 하지 않는다. 쉬는 사이에 한 일도 다음 차례에 적으므로 마지막 것이 빠지지 않는다.
        writer.scheduleWithFixedDelay(::write, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS)
    }

    // 출력을 읽는 thread 하나가 부른다. 늦으면 agent가 멈추므로 받아 두기만 한다.
    fun add(action: AgentAction) {
        last = Acted(action, (last?.count ?: 0) + 1, Instant.now(clock))
    }

    // 적던 것이 있으면 잠시 기다리고, 남은 것은 버린다. 끝난 시도의 것은 보여 주지 않는다.
    // DB가 답하지 않으면 다 기다리지 않는다. 늦게 적혀도 끝난 시도의 것이라 보이지 않는다.
    override fun close() {
        writer.shutdown()
        try {
            writer.awaitTermination(CLOSE_LIMIT.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // 서버가 멈추는 중이다. agent가 끝난 결과를 여기서 잃지 않게 부른 쪽이 정하게 한다.
            Thread.currentThread().interrupt()
        }
    }

    private fun write() {
        val acted: Acted = last?.takeIf { it !== saved } ?: return
        try {
            save(AttemptActivity(acted.action.kind, acted.action.target?.let { describe(it) }, acted.count, acted.at))
            saved = acted
        } catch (e: Exception) {
            // DB가 끊기면 몇 초마다 되풀이된다. 시도마다 한 번만 남긴다.
            if (!failed) log.warn("agent가 한 일을 적지 못했다. 실행은 계속한다: attempt={}", attempt.value, e)
            failed = true
        }
    }

    // 다듬기 전에도 가린다. 빈칸이 연달아 든 값은 다듬으면 달라진다. 다듬은 뒤에 또 가린다. 보이지 않는 글자를 빼면 끊겨 있던 비밀 값이 이어진다. 자른 뒤에 가리면 잘린 조각이 남는다.
    private fun describe(target: String): String? = secrets.mask(oneLine(secrets.mask(target))).shorten(MAX_TARGET_LENGTH).ifEmpty { null }

    // 줄바꿈과 빈칸은 하나로 줄이고, 제어 문자와 보이지 않거나 글의 방향을 바꾸는 글자는 뺀다.
    private fun oneLine(text: String): String {
        val line = StringBuilder()
        text.codePoints().forEach { code ->
            when {
                Character.isWhitespace(code) || Character.isSpaceChar(code) -> if (line.isNotEmpty() && line.last() != ' ') line.append(' ')
                Character.getType(code).toByte() !in HIDDEN -> line.appendCodePoint(code)
            }
        }
        return line.trim().toString()
    }

    private class Acted(val action: AgentAction, val count: Int, val at: Instant)

    companion object {
        const val MAX_TARGET_LENGTH = 200
        private val CLOSE_LIMIT: Duration = Duration.ofSeconds(1)
        private val HIDDEN: Set<Byte> = setOf(Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED)
    }
}
