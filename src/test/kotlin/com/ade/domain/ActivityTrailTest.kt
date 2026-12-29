package com.ade.domain

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

@ExtendWith(OutputCaptureExtension::class)
class ActivityTrailTest {
    private val saved: MutableList<AttemptActivity> = CopyOnWriteArrayList()
    private val now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val secrets = ServerSecrets(ResourceCredentials(mapOf("main" to CREDENTIAL)), listOf(GITHUB))

    @Test
    @DisplayName("자주 일해도 간격마다 한 번만 적고, 쉬는 사이에 한 마지막 일도 빠지지 않는다. 새로 한 일이 없으면 적지 않는다")
    fun savesLastOfEachInterval() {
        trail(Duration.ofMillis(200)) { saved += it }.use { trail ->
            val startedAt: Long = System.nanoTime()
            repeat(1000) {
                trail.add(AgentAction(ActionKind.READ, "file-$it"))
                Thread.sleep(0, 500_000)
            }
            waitUntil { saved.lastOrNull()?.count == 1000 }
            assertEquals("READ file-999 1000 $now", saved.last().let { "${it.kind} ${it.target} ${it.count} ${it.at}" })
            assertTrue(saved.size <= Duration.ofNanos(System.nanoTime() - startedAt).toMillis() / 200, "${saved.size}")

            val before: Int = saved.size
            Thread.sleep(600)
            assertEquals(before, saved.size)
        }
    }

    @Test
    @DisplayName("적는 것이 늦거나 멈춰도 받는 쪽과 닫는 쪽은 기다리지 않는다")
    fun doesNotBlock() {
        val hung = CountDownLatch(1)
        val release = CountDownLatch(1)
        val trail: ActivityTrail = trail(Duration.ofMillis(10)) {
            hung.countDown()
            release.await()
            saved += it
        }
        trail.add(AgentAction(ActionKind.READ, "a"))
        assertTrue(hung.await(10, TimeUnit.SECONDS))

        val startedAt: Long = System.nanoTime()
        repeat(100_000) { trail.add(AgentAction(ActionKind.READ, "b")) }
        assertTrue(Duration.ofNanos(System.nanoTime() - startedAt) < Duration.ofSeconds(2))
        trail.close()
        assertTrue(Duration.ofNanos(System.nanoTime() - startedAt) < Duration.ofSeconds(5))

        // 닫을 때 하던 것까지만 적는다. 쓰던 thread도 끝난다.
        release.countDown()
        waitUntil { saved.size == 1 && Thread.getAllStackTraces().keys.none { it.name == "agent-activity" } }
        trail.add(AgentAction(ActionKind.READ, "c"))
        Thread.sleep(100)
        assertEquals(listOf("a"), saved.map { it.target })
    }

    @Test
    @DisplayName("닫으면 하던 것이 끝나기를 기다린다. 그 뒤에는 적지 않는다")
    fun waitsForWriteInProgress() {
        val writing = CountDownLatch(1)
        val trail: ActivityTrail = trail(Duration.ofMillis(10)) {
            writing.countDown()
            Thread.sleep(200)
            saved += it
        }
        trail.add(AgentAction(ActionKind.READ, "a"))
        writing.await()
        trail.add(AgentAction(ActionKind.READ, "b"))
        trail.close()
        assertEquals(listOf("a"), saved.map { it.target })
    }

    @Test
    @DisplayName("적지 못하면 다음 차례에 마지막 것을 다시 적는다. 로그는 한 번만 남긴다")
    fun retriesQuietly(output: CapturedOutput) {
        var tries = 0
        trail(Duration.ofMillis(10)) {
            if (++tries <= 5) throw IllegalStateException("DB가 없다")
            saved += it
        }.use { trail ->
            trail.add(AgentAction(ActionKind.COMMAND, "make"))
            waitUntil { saved.isNotEmpty() }
        }
        assertEquals("make 1", saved.single().let { "${it.target} ${it.count}" })
        assertEquals(1, output.all.split("agent가 한 일을 적지 못했다").size - 1)
    }

    @Test
    @DisplayName("닫는 사이에 서버가 멈추면 예외를 던지지 않고 표시만 남긴다. 끝난 agent의 결과를 잃지 않는다")
    fun keepsInterrupt() {
        val trail: ActivityTrail = trail(Duration.ofMillis(10)) { saved += it }
        Thread.currentThread().interrupt()
        trail.close()
        assertTrue(Thread.interrupted())
    }

    @Test
    @DisplayName("한 줄로 줄이고, 제어 문자와 글의 방향을 바꾸는 글자를 빼고, 길면 글자를 쪼개지 않고 자른다. HTML은 글자로 둔다")
    fun cleansText() {
        assertEquals("cd auth ./gradlew test", describe("  cd auth\r\n\t./gradlew\u0000 \u2028 test\n"))
        assertEquals("[31mab", describe("\u001b[31ma\u202e\u200b\ud800b"))
        assertEquals("<script>alert(1)</script>", describe("<script>alert(1)</script>"))
        assertEquals(null, describe(" \n\u0007"))
        assertEquals(null, describe(null))

        val cut: String = checkNotNull(describe("a" + "😀".repeat(500)))
        assertEquals("a" + "😀".repeat(99) + "…", cut)
        assertEquals(201, describe("x".repeat(1_000_000))?.length)
    }

    @Test
    @DisplayName("서버가 아는 비밀 값을 가린다. 바꿔 적었거나, 보이지 않는 글자로 끊었거나, 자르는 곳에 걸려도 남지 않는다")
    fun masksSecrets() {
        assertEquals("curl -H *** ***", describe("curl -H $CREDENTIAL $GITHUB"))
        assertEquals("echo ***", describe("echo ${GITHUB.take(20)}\u0000${GITHUB.drop(20)}"))
        // GitHub App이 받는 token은 값을 모른다.
        assertEquals("curl ***", describe("curl ghs_16C7e42F292c6912E7710c838347Ae178B4a"))
        assertEquals("git clone https://x:***@github.com/a/b", describe("git clone https://x:github_pat_11ABCDEFG0123456789_abcdefghij@github.com/a/b"))
        val encoded: String = Base64.getEncoder().encodeToString("x:$GITHUB".toByteArray())
        assertFalse(encoded.drop(8).take(20) in checkNotNull(describe("echo $encoded")))
        val split: String = checkNotNull(describe("x".repeat(190) + CREDENTIAL))
        assertEquals("x".repeat(190) + "***", split)
    }

    @Test
    @DisplayName("서버가 모르는 비밀 값도 흔한 모양이면 가리고, 변수의 이름과 보통 명령은 그대로 둔다")
    fun masksShapes() {
        mapOf(
            "curl -H \"Authorization: Bearer abc.def\" https://a.dev" to "curl -H \"Authorization: Bearer ***\" https://a.dev",
            "OPENAI_API_KEY=sk-proj-1234 node a.js" to "OPENAI_API_KEY=*** node a.js",
            "export DB_PASSWORD='hunter2' && make" to "export DB_PASSWORD='***' && make",
            "mysql mysql://root:hunter2@db/x" to "mysql mysql://root:***@db/x",
            "echo eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc_def" to "echo ***",
            "echo '-----BEGIN RSA PRIVATE KEY-----\nMIIEabc\n'" to "echo '-----BEGIN RSA PRIVATE KEY-----*** '",
        ).forEach { (command, masked) -> assertEquals(masked, describe(command)) }
        listOf("API_KEY=\$KEY ./run", "grep -rn token= src", "curl http://localhost:8080/a@b", "./gradlew test --tests '*TokenTest'", "git show HEAD:src/a.kt")
            .forEach { assertEquals(it, describe(it)) }
        val started: Long = System.nanoTime()
        describe("PASSWORD".repeat(100_000) + "a://".repeat(100_000))
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
    }

    private fun describe(target: String?): String? {
        saved.clear()
        trail(Duration.ofMillis(1)) { saved += it }.use { trail ->
            trail.add(AgentAction(ActionKind.COMMAND, target))
            waitUntil { saved.isNotEmpty() }
        }
        return saved.single().target
    }

    private fun trail(interval: Duration, save: (AttemptActivity) -> Unit) = ActivityTrail(AttemptId("att_1"), secrets, Clock.fixed(now, ZoneOffset.UTC), interval, save)

    private fun waitUntil(condition: () -> Boolean) {
        val end: Long = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < end) { "기다려도 되지 않는다" }
            Thread.sleep(5)
        }
    }

    companion object {
        private const val CREDENTIAL = "sk-ant-oat01-aB3dE6gH9kL2mN5pQ8rS1tU4vW7xY0z"
        private const val GITHUB = "a-token-without-prefix-0123456789"
    }
}
