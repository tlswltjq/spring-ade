package com.ade

import com.ade.domain.TriageLimits
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class TriageSettingsTest {
    private val context: ApplicationContextRunner = ApplicationContextRunner().withUserConfiguration(AdeConfiguration::class.java, UnknownSettings::class.java)
        .withPropertyValues("ade.worker.enabled=false", "ade.repositories[0].name=octo/sample", "ade.repositories[0].base-branch=main")

    @Test
    @DisplayName("24시간에 분류하는 이슈의 상한은 30개이고 설정으로 바꾼다. 1보다 작으면 서버가 뜨지 않는다")
    fun limitsPerDay() {
        context.run { assertEquals(30, it.getBean(TriageLimits::class.java).perDay) }
        context.withPropertyValues("ade.triage.per-day=5").run { assertEquals(5, it.getBean(TriageLimits::class.java).perDay) }
        context.withPropertyValues("ade.triage.per-day=0").run {
            assertEquals("ade.triage.per-day는 1 이상이어야 합니다.", generateSequence(it.startupFailure) { e -> e.cause }.last().message)
        }
    }
}
