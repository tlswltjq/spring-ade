package com.ade.domain

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.springframework.stereotype.Component

// 규칙을 확인하고 GitHub에 병합을 시키는 동안과, 규칙을 저장하는 동안 잡는다. 끄는 요청이 끝난 뒤에는 병합이 하나도 일어나지 않는다.
// GitHub를 부르는 동안 DB의 행을 잠그지 않으려고 memory에 둔다. 서버는 하나만 켠다.
@Component
class AutoMergeLock {
    private val lock = ReentrantLock()

    fun <T> locking(action: () -> T): T = lock.withLock(action)
}
