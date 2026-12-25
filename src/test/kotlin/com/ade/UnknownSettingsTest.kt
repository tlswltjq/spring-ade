package com.ade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

class UnknownSettingsTest {
    private val context: ApplicationContextRunner = ApplicationContextRunner().withUserConfiguration(AdeConfiguration::class.java, UnknownSettings::class.java)
        .withPropertyValues("ade.worker.enabled=false", "ade.repositories[0].name=octo/sample", "ade.repositories[0].base-branch=main")

    @Test
    @DisplayName("이름에 오타가 난 설정이 있으면 서버가 뜨지 않고, 그 이름을 모두 알려 준다. 값은 보여 주지 않는다")
    fun rejectsTypos() {
        context.withPropertyValues("ade.worker.max-fixs=0", "ade.repositories[0].check[0].run=ls", "ade.github.tokn=secret-1").run {
            val messages: List<String> = generateSequence(it.startupFailure) { e -> e.cause }.map { e -> e.message.orEmpty() }.toList()
            assertEquals(
                "모르는 설정입니다: ade.github.tokn, ade.repositories[0].check[0].run, ade.worker.max-fixs. 이름에 오타가 없는지 확인해 주세요.",
                messages.last(),
            )
            assertEquals(emptyList<String>(), messages.filter { message -> "secret-1" in message })
        }
    }

    @Test
    @DisplayName("AdeProperties를 거치지 않고 읽는 설정과 다른 표기로 적은 이름은 받는다")
    fun acceptsKnownNames() {
        context.withPropertyValues(
            "ade.worker.interval=2s", "ade.worker.initial-delay=1h", "ade.worker.pullRequestInterval=5m", "ade.metrics.interval=1m", "ade.metrics=",
            "ade.worker.maxFixes=0", "ade.model-prices[gpt-9.9].input=1", "ade.model-prices[gpt-9.9].output=1", "ade.model-prices[gpt-9.9].cache-read=1", "ade.model-prices[gpt-9.9].cache-write=1",
        ).run { assertNull(it.startupFailure) }
    }

    @Test
    @DisplayName("목록을 여러 곳에 적었으면 쓰지 않는 곳의 나머지는 오타로 보지 않는다. 쓰는 곳의 오타는 찾는다")
    fun ignoresReplacedList() {
        val file = MapPropertySource("file", mapOf("ade.repositories[0].checks[1].paths[0]" to "auth", "ade.repositories[0].checks[1].time-limit" to "1m", "ade.repositories[1].name" to "octo/other"))
        fun find(vararg arguments: Pair<String, String>): List<String> {
            val environment = StandardEnvironment()
            environment.propertySources.addFirst(file)
            environment.propertySources.addFirst(MapPropertySource("arguments", mapOf("ade.repositories[0].name" to "octo/sample", "ade.repositories[0].base-branch" to "main", *arguments)))
            return UnknownSettings.find(environment)
        }

        assertEquals(emptyList<String>(), find())
        assertEquals(emptyList<String>(), UnknownSettings.find(StandardEnvironment().apply {
            propertySources.addFirst(file)
            // 파일의 목록을 비웠다.
            propertySources.addFirst(MapPropertySource("arguments", mapOf("ade.repositories" to "")))
        }))
        assertEquals(listOf("ade.repositories[0].imge"), find("ade.repositories[0].imge" to "x"))
    }
}
