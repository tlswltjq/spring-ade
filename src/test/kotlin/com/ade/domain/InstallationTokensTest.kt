package com.ade.domain

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class InstallationTokensTest {
    private var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val clock: Clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneId.of("UTC")
        override fun withZone(zone: ZoneId): Clock = this
    }

    // 새로 받은 차례대로 "설치/저장소"다.
    private val issued: MutableList<String> = CopyOnWriteArrayList()
    private var failure: RuntimeException? = null
    private val tokens = InstallationTokens(
        object : InstallationTokenIssuer {
            override fun issue(installationId: Long, repositoryId: Long, checks: Boolean): InstallationToken {
                Thread.sleep(50)
                failure?.let { throw it }
                issued += "$installationId/$repositoryId" + if (checks) "/checks" else ""
                return InstallationToken("token-${issued.size}", now.plus(Duration.ofHours(1)))
            }
        },
        clock,
    )

    @Test
    @DisplayName("저장소마다 받은 token을 다시 쓰고, 끝나기 전에 새로 받는다")
    fun reuses() {
        val first: String = tokens.get(1, 10)
        assertNotEquals(first, tokens.get(1, 11))
        assertEquals(first, tokens.get(1, 10))
        assertEquals(listOf("1/10", "1/11"), issued)

        now = now.plus(Duration.ofMinutes(49))
        assertEquals(first, tokens.get(1, 10))
        now = now.plus(Duration.ofMinutes(1))
        assertNotEquals(first, tokens.get(1, 10))
        assertEquals(listOf("1/10", "1/11", "1/10"), issued)
    }

    @Test
    fun separatesChecksFromRepositoryAccess() {
        val normal = tokens.get(1, 10)
        val checks = tokens.get(1, 10, checks = true)
        assertNotEquals(normal, checks)
        assertEquals(checks, tokens.get(1, 10, checks = true))
        tokens.discard(checks)
        assertEquals(normal, tokens.get(1, 10))
        assertNotEquals(checks, tokens.get(1, 10, checks = true))
        assertEquals(listOf("1/10", "1/10/checks", "1/10/checks"), issued)
    }

    @Test
    @DisplayName("여럿이 함께 물어도 한 번만 받는다")
    fun issuesOnce() {
        val got: List<String> = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val futures: List<Future<String>> = List(20) { executor.submit<String> { tokens.get(1, 10) } }
            futures.map { it.get() }
        }

        assertEquals(setOf("token-1"), got.toSet())
        assertEquals(listOf("1/10"), issued)
    }

    @Test
    @DisplayName("거절당한 token만 버린다. 늦게 온 거절이 그사이 받은 새 token을 버리지 않는다")
    fun discards() {
        val first: String = tokens.get(1, 10)
        val other: String = tokens.get(1, 11)

        tokens.discard(first)
        val second: String = tokens.get(1, 10)
        assertNotEquals(first, second)
        tokens.discard(first)

        assertEquals(second, tokens.get(1, 10))
        assertEquals(other, tokens.get(1, 11))
    }

    @Test
    @DisplayName("받지 못한 것은 남기지 않는다. 다음에 다시 받는다")
    fun forgetsFailure() {
        failure = GitHubUnavailableException("끊겼다")
        assertThrows(GitHubUnavailableException::class.java) { tokens.get(1, 10) }

        failure = null
        assertEquals("token-1", tokens.get(1, 10))
    }
}
