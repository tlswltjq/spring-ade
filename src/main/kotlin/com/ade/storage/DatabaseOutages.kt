package com.ade.storage

import java.sql.SQLException
import java.sql.SQLTransientConnectionException

// 저장할 내용과 상관없는 DB의 실패인지. 다시 하면 될 수 있다.
fun isDatabaseOutage(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(MAX_CAUSES).any {
    // 08은 연결이 없거나 끊긴 것이고, 40은 다른 트랜잭션의 lock에 걸려 되돌린 것이다.
    it is SQLTransientConnectionException || (it is SQLException && (it.sqlState?.take(2) in setOf("08", "40") || it.message == CLOSED))
}

private const val MAX_CAUSES = 20

// 끊긴 것을 알고 HikariCP가 버린 연결을 쓰면 SQLState 없이 이 말만 온다.
private const val CLOSED = "Connection is closed"

// 서로를 기다려 MySQL이 끊었는지. 잠금을 기다리다 시간이 다 된 것도 Spring은 같은 예외로 던진다. 그것까지 다시 하면 기다리는 시간만 몇 배가 된다.
fun isDeadlock(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(MAX_CAUSES).any { it is SQLException && it.errorCode == DEADLOCK }

// MySQL의 ER_LOCK_DEADLOCK.
private const val DEADLOCK = 1213
