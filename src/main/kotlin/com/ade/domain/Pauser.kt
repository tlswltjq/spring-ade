package com.ade.domain

import java.time.Duration

// 이 thread를 잠깐 쉬게 한다. Clock으로 시간을 재며 오래 기다리는 곳에서 쓴다. 테스트는 쉬는 대신 그만큼 시계를 돌린다.
fun interface Pauser {
    // 서버가 멈추는 중이면 InterruptedException이다.
    fun pause(duration: Duration)
}
