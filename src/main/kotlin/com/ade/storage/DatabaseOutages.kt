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
