package com.ade.api

import com.ade.application.ReportRunState
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 접수만 하는 서버에서도 대기열을 볼 수 있게 worker와 상관없이 돈다.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class MetricsScheduler(
    private val reportRunState: ReportRunState,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${ade.metrics.interval:15s}")
    fun report() {
        try {
            reportRunState.execute()
        } catch (e: Exception) {
            log.warn("지표로 내보낼 상태를 읽지 못했다", e)
        }
    }
}
