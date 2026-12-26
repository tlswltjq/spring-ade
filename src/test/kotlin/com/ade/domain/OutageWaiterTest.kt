package com.ade.domain

import java.sql.SQLException
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

@Timeout(20)
class OutageWaiterTest {
    // 커밋한 뒤에 할 일.
    private var afterCommit: () -> Unit = {}
    private var tries = 0

    private fun waiter(limit: Duration = Duration.ofMinutes(1)) = OutageWaiter(
        RecoveryPolicy(maxInterruptions = 1, outageLimit = limit),
        TransactionTemplate(
            object : AbstractPlatformTransactionManager() {
                override fun doGetTransaction(): Any = Any()

                override fun doBegin(transaction: Any, definition: TransactionDefinition) {}

                override fun doCommit(status: DefaultTransactionStatus) = afterCommit()

                override fun doRollback(status: DefaultTransactionStatus) {}
            },
        ),
    )

    @Test
    @DisplayName("GitHub나 DB에 닿지 않으면 기다렸다가 다시 한다. GitHub가 기다리라고 한 시간은 지킨다")
    fun repeatsUntilReachable() {
        val failures: MutableList<Exception> = mutableListOf(
            GitHubUnavailableException("502", retryAfter = Duration.ofSeconds(2)),
            IllegalStateException(SQLException("끊겼다", "08S01")),
        )
        val startedAt: Long = System.nanoTime()

        assertEquals("답", waiter().run { failures.removeFirstOrNull()?.let { throw it } ?: "답" })

        assertTrue(Duration.ofNanos(System.nanoTime() - startedAt) >= Duration.ofSeconds(4))
    }

    @Test
    @DisplayName("다른 실패는 다시 하지 않고, 상한보다 오래 기다려야 하거나 취소를 받으면 그만둔다")
    fun stopsWaiting() {
        fun <E : Exception> assertGivesUp(expected: E, waiter: OutageWaiter, isCanceled: () -> Boolean = { false }) {
            tries = 0
            assertSame(expected, assertThrows(Exception::class.java) { waiter.run(isCanceled) { tries++; throw expected } })
        }

        assertGivesUp(TaskPreparationException("이슈가 없다"), waiter())
        assertEquals(1, tries)
        assertGivesUp(GitHubUnavailableException("한도", retryAfter = Duration.ofHours(1)), waiter())
        assertEquals(1, tries)
        assertGivesUp(GitHubUnavailableException("502"), waiter(limit = Duration.ofSeconds(2)))
        assertEquals(2, tries)
        assertGivesUp(GitHubUnavailableException("한도", retryAfter = Duration.ofSeconds(30)), waiter(), isCanceled = { true })
        assertEquals(1, tries)
    }

    @Test
    @DisplayName("저장됐는데 답만 받지 못했으면 다시 저장하지 않는다")
    fun savesOnce() {
        val saved: MutableList<String> = mutableListOf()
        afterCommit = {
            afterCommit = {}
            throw IllegalStateException(SQLException("답이 오지 않았다", "08007"))
        }

        waiter().save(isSaved = { saved.isNotEmpty() }) { saved += "결과" }

        assertEquals(listOf("결과"), saved)
    }
}
