package com.ade

import com.ade.domain.ResourceType
import java.nio.file.Path
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.PropertySource
import org.springframework.core.io.FileSystemResource

// 처음 쓰는 사람이 복사하는 설정 예시(ade-local.example.yml)가 서버의 설정, docker/compose.yml과 맞는지 본다.
class ExampleSettingsTest {
    private val source: PropertySource<*> = YamlPropertySourceLoader().load("example", FileSystemResource("ade-local.example.yml")).single()

    @Test
    @DisplayName("예시의 모양이 서버의 설정과 맞고, 채울 곳은 비어 있다")
    fun bindsWithBlanks() {
        val properties: AdeProperties = Binder(checkNotNull(ConfigurationPropertySource.from(source))).bind("ade", AdeProperties::class.java).get()

        assertEquals("", properties.github.token)
        val resource: AdeProperties.Resource = properties.resources.single()
        assertEquals(ResourceType.CLAUDE_SUBSCRIPTION to "", resource.type to resource.credential)
        val repository: AdeProperties.Repository = properties.repositories.single()
        assertEquals("" to "main", repository.name to repository.baseBranch)
        assertEquals("./gradlew test", repository.checks.single().run)
        assertEquals("kotlin-backend", properties.defaultAgent)
    }

    @Test
    @DisplayName("체험의 설정은 가짜 GitHub와 가짜 token만 쓰고 화면에 가짜라고 적는다. 서버의 기본 설정에는 그런 글이 없다")
    fun demoUsesOnlyFakes() {
        val demo: PropertySource<*> = YamlPropertySourceLoader().load("demo", FileSystemResource("demo/settings.yml")).single()

        listOf("api-url", "git-url").forEach { assertEquals("\${ADE_DEMO_GITHUB}", demo.getProperty("ade.github.$it").toString(), it) }
        assertEquals("not-a-real-token", demo.getProperty("ade.github.token").toString())
        assertEquals("not-a-real-credential", demo.getProperty("ade.resources[0].credential").toString())
        assertTrue("모두 가짜입니다" in demo.getProperty("ade.notice").toString())
        val server: PropertySource<*> = YamlPropertySourceLoader().load("server", FileSystemResource("src/main/resources/application.yml")).single()
        assertNull(server.getProperty("ade.notice"))
    }

    @Test
    @DisplayName("예시의 DB 접속 정보가 compose의 MySQL과 같다")
    fun matchesComposeDatabase() {
        val compose: String = Path.of("docker/compose.yml").readText()

        fun example(name: String): String = source.getProperty("spring.datasource.$name").toString()
        assertEquals("jdbc:mysql://127.0.0.1:3307/ade", example("url"))
        listOf("127.0.0.1:\${ADE_DB_PORT:-3307}:3306", "MYSQL_DATABASE: ade", "MYSQL_USER: ${example("username")}\n", "MYSQL_PASSWORD: ${example("password")}\n")
            .forEach { assertTrue(compose.contains(it), it) }
    }
}
