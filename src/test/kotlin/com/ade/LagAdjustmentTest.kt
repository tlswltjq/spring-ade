package com.ade

import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.CannotAcquireLockException

class LagAdjustmentTest {
    private fun failure(code: Int) = CannotAcquireLockException("잠금 실패", SQLException("lock", "40001", code))

    @Test
    fun retriesRolledBackAdjustment() {
        var attempts = 0
        adjustLag {
            if (++attempts == 1) throw failure(1213)
        }
        assertEquals(2, attempts)
    }

    @Test
    fun propagatesRepeatedDeadlocksAndLockTimeouts() {
        for ((code, limit) in listOf(1213 to 3, 1205 to 1)) {
            var attempts = 0
            val error = failure(code)
            assertEquals(error, assertThrows<CannotAcquireLockException> {
                adjustLag {
                    attempts++
                    throw error
                }
            })
            assertEquals(limit, attempts)
        }
    }
}
