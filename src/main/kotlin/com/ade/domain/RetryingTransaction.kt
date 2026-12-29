package com.ade.domain

import com.ade.storage.isDeadlock
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

// 사용자의 요청을 트랜잭션 하나로 실행하고, 다른 트랜잭션과 deadlock이 생겨 MySQL이 중단하면 처음부터 다시 실행한다.
// 중단된 트랜잭션은 저장한 것이 없으므로 다시 실행해도 된다. work는 DB만 바꿔야 한다. 이미 열린 트랜잭션 안에서 호출하면 그 전체가 롤백되므로 다시 실행하지 않는다.
@Component
class RetryingTransaction(private val transactionTemplate: TransactionTemplate) {
    fun <T> execute(work: () -> T): T {
        repeat(DEADLOCK_RETRIES) {
            try {
                return runInTransaction(work)
            } catch (e: RuntimeException) {
                if (TransactionSynchronizationManager.isActualTransactionActive() || !isDeadlock(e)) throw e
            }
        }
        return runInTransaction(work)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> runInTransaction(work: () -> T): T = transactionTemplate.execute { work() } as T

    companion object {
        private const val DEADLOCK_RETRIES = 5
    }
}
