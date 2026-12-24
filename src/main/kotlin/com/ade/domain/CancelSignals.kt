package com.ade.domain

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import org.springframework.stereotype.Component

// 실행 중인 작업을 멈추라는 신호. 취소를 받았는지는 DB가 정하고(TaskMover), 신호는 돌고 있는 명령을 빨리 멈추는 데만 쓴다.
@Component
class CancelSignals {
    private val signals = ConcurrentHashMap<TaskId, CancelSignal>()

    // 작업이 RUNNING으로 보이기 전에 연다. 그래야 RUNNING을 보고 온 취소가 신호를 놓치지 않는다.
    fun open(id: TaskId): CancelSignal = CancelSignal().also { signals[id] = it }

    fun find(id: TaskId): CancelSignal? = signals[id]

    fun close(id: TaskId) {
        signals.remove(id)
    }
}

class CancelSignal {
    // 신호가 오면 끝난다. 다른 것과 함께 기다릴 때 쓴다.
    val received = CompletableFuture<Unit>()

    val isReceived: Boolean get() = received.isDone

    fun send() {
        received.complete(Unit)
    }
}
