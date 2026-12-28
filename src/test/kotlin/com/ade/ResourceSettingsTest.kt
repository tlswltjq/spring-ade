package com.ade

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.builder.SpringApplicationBuilder

class ResourceSettingsTest {
    @Test
    @DisplayName("자원의 설정이 맞지 않으면 DB에 닿기 전에 멈춘다. DB의 모양을 바꾼 뒤에 멈추면 이전 버전으로 돌아가기 어렵다")
    fun stopsBeforeMigration() {
        val keys: List<String> = listOf("a", "b").flatMapIndexed { index, name ->
            listOf("name=$name", "type=anthropic-api-key", "credential=not-a-real-key", "budget-usd=1").map { "--ade.resources[$index].$it" }
        }
        // 닿을 수 없는 DB다. 먼저 연결하면 다른 까닭으로 멈춘다.
        val failure: Throwable = assertThrows { SpringApplicationBuilder(AdeApplication::class.java).run("--spring.datasource.url=jdbc:mysql://127.0.0.1:1/none", *keys.toTypedArray()).close() }

        assertEquals("같은 type의 자원은 하나만 등록할 수 있습니다: a, b", generateSequence(failure) { it.cause }.last().message)
    }
}
