package com.ade

import com.ade.domain.Pauser
import java.time.Clock
import java.time.Duration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

// 지금 시각을 주는 Clock(시계)과, 시계를 보며 쉬는 Pauser. 시각은 Instant.now(clock)으로 얻는다.
@Configuration(proxyBeanMethods = false)
class ClockConfiguration {
    // DB(datetime(6))는 마이크로초까지 담는다. 처음 돌려주는 값과 다시 읽은 값이 같도록 마이크로초 단위로 맞춘다.
    @Bean
    fun clock(): Clock = Clock.tick(Clock.systemUTC(), Duration.ofNanos(1_000))

    @Bean
    fun pauser(): Pauser = Pauser { Thread.sleep(it) }
}
