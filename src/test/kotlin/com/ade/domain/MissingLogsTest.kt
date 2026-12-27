package com.ade.domain

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class MissingLogsTest {
    private var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
    private val missingLogs = MissingLogs(object : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    })

    @Test
    @DisplayName("로그가 없던 commit은 10분이 지난 뒤에 다시 본다. 다른 commit은 바로 본다")
    fun checksAgainLater() {
        missingLogs.add(TaskId("tsk_1"), "c1")

        assertEquals(listOf(true, false, false), listOf("tsk_1" to "c1", "tsk_1" to "c2", "tsk_2" to "c1").map { (task, commit) -> missingLogs.isRecent(TaskId(task), commit) })
        now += Duration.ofMinutes(9)
        assertEquals(true, missingLogs.isRecent(TaskId("tsk_1"), "c1"))
        now += Duration.ofMinutes(1)
        assertEquals(false, missingLogs.isRecent(TaskId("tsk_1"), "c1"))
    }
}
