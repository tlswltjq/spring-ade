package com.ade.api

import com.ade.ConditionalOnAppMode
import com.ade.application.HandleDeliveries
import com.ade.application.SynchronizeInstallations
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

// Presentation 레이어. HTTP 요청 대신 시간이 Business를 호출한다. 작업을 실행하지 않는 서버도 권한을 잃은 것은 알아야 하므로 worker와 상관없이 돈다.
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnAppMode
class InstallationScheduler(
    private val synchronizeInstallations: SynchronizeInstallations,
    private val handleDeliveries: HandleDeliveries,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    // webhook이 닿지 않는 서버도 있고, 서버가 꺼진 사이의 webhook은 다시 오지 않는다.
    @Scheduled(initialDelayString = "\${ade.app.first-sync-delay:0s}", fixedDelayString = "5m")
    fun synchronize() {
        try {
            synchronizeInstallations.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            // 되풀이될 수 있어 stack trace는 남기지 않는다.
            log.warn("GitHub App의 설치를 읽지 못했다. 5분 뒤에 다시 한다: {}", e.toString())
        }
    }

    @Scheduled(initialDelayString = "0s", fixedDelayString = "3s")
    fun handleDeliveries() {
        try {
            handleDeliveries.execute()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.error("받아 둔 webhook을 처리하는 중 예상하지 못한 오류", e)
        }
    }
}
