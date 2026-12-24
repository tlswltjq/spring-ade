package com.ade

import com.ade.domain.ResourceType
import java.nio.file.Path
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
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
    @DisplayName("예시의 DB 접속 정보가 compose의 MySQL과 같다")
    fun matchesComposeDatabase() {
        val compose: String = Path.of("docker/compose.yml").readText()

        fun example(name: String): String = source.getProperty("spring.datasource.$name").toString()
        assertEquals("jdbc:mysql://127.0.0.1:3307/ade", example("url"))
        listOf("127.0.0.1:\${ADE_DB_PORT:-3307}:3306", "MYSQL_DATABASE: ade", "MYSQL_USER: ${example("username")}\n", "MYSQL_PASSWORD: ${example("password")}\n")
            .forEach { assertTrue(compose.contains(it), it) }
    }
}
