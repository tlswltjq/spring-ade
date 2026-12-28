package com.ade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

class UnitlessSettingsTest {
    private val context: ApplicationContextRunner = ApplicationContextRunner().withUserConfiguration(AdeConfiguration::class.java, UnitlessSettings::class.java)
        .withPropertyValues("ade.worker.enabled=false", "ade.repositories[0].name=octo/sample", "ade.repositories[0].base-branch=main")

    @Test
    @DisplayName("시간과 크기를 단위 없이 적으면 서버가 뜨지 않고, 그 이름과 적는 예를 모두 알려 준다")
    fun rejectsUnitless() {
        context.withPropertyValues("ade.worker.outage-limit=2", "ade.worker.minFreeDisk=5", "ade.repositories[0].checks[0].paths[0]=.", "ade.repositories[0].checks[0].run=ls", "ade.repositories[0].checks[0].time-limit=15", "ade.metrics.interval=15").run {
            assertEquals(
                "단위를 적지 않은 설정입니다: ade.metrics.interval(예: 30s, 15m, 2h), ade.repositories[0].checks[0].time-limit(예: 30s, 15m, 2h), " +
                    "ade.worker.min-free-disk(예: 500MB, 5GB), ade.worker.outage-limit(예: 30s, 15m, 2h). 숫자 뒤에 단위를 붙여 주세요.",
                generateSequence(it.startupFailure) { e -> e.cause }.last().message,
            )
        }
    }

    @Test
    @DisplayName("단위를 붙인 값과 0은 받는다. 다른 설정의 숫자는 보지 않는다")
    fun acceptsUnits() {
        context.withPropertyValues(
            "ade.worker.outage-limit=PT2H", "ade.worker.min-free-disk=0", "ade.worker.initial-delay=0", "ade.worker.interval=500ms", "ade.app.first-sync-delay=90s", "ade.worker.concurrency=3",
        ).run { assertNull(it.startupFailure) }
    }

    @Test
    @DisplayName("다른 이름을 가리켜 적은 값도 푼 뒤에 본다")
    fun resolvesReferences() {
        val environment = StandardEnvironment()
        environment.propertySources.addFirst(MapPropertySource("file", mapOf("limit" to "2", "ade.worker.outage-limit" to "\${limit}", "ade.worker.interval" to "\${none:3s}")))
        assertEquals(listOf("ade.worker.outage-limit"), UnitlessSettings.find(environment).map { it.name })
    }
}
