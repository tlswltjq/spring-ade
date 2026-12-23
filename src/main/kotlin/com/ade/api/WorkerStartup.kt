package com.ade.api

import com.ade.ConditionalOnWorker
import com.ade.application.PrepareWorker
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.stereotype.Component

// 서버를 시작할 때 한 번, scheduler가 움직이기 전에 실행한다. 환경이 준비되지 않았으면 서버가 뜨지 않는다.
@Component
@ConditionalOnWorker
class WorkerStartup(
    private val prepareWorker: PrepareWorker,
) : SmartInitializingSingleton {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun afterSingletonsInstantiated() {
        val removed: Int = prepareWorker.execute()
        if (removed > 0) {
            log.warn("서버가 멈출 때 돌고 있던 container를 지웠다: {}개", removed)
        }
    }
}
