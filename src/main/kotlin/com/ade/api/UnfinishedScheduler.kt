package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.ExpireUnfinished
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

// 만료된 보관본을 지운다. 서버가 꺼져 있던 동안 만료된 것은 켜자마자 지운다. 지우기 전에도 만료된 것은 내려받지 못한다.
@Component
@ConditionalOnAppMode
class UnfinishedScheduler(
    private val expireUnfinished: ExpireUnfinished,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "0s", fixedDelayString = "1m")
    fun expire() {
        try {
            expireUnfinished.execute()
        } catch (e: Exception) {
            log.warn("만료된 보관본을 지우지 못했다", e)
        }
    }
}
