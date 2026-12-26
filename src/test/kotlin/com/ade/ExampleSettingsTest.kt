package com.ade

import com.ade.domain.AgentRuntime
import com.ade.domain.ContainerPlace
import com.ade.domain.ResourceType
import com.ade.domain.RuntimeType
import java.nio.file.Path
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySource
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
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
    @DisplayName("저장소의 runtime이 image, network, proxy를 고른다. 적지 않으면 Java다. 이름은 compose와 같다")
    fun choosesRuntime() {
        val properties: AdeProperties = Binder(
            MapConfigurationPropertySource(
                mapOf(
                    "ade.repositories[0].name" to "octo/java", "ade.repositories[0].base-branch" to "main",
                    "ade.repositories[1].name" to "octo/web", "ade.repositories[1].base-branch" to "main", "ade.repositories[1].runtime" to "node",
                    "ade.repositories[2].name" to "octo/ml", "ade.repositories[2].base-branch" to "main", "ade.repositories[2].runtime" to "python",
                    "ade.repositories[2].image" to "my-python", "ade.container.node.volume" to "my-node",
                ),
            ),
        ).bind("ade", AdeProperties::class.java).get()

        val runtimes: List<AgentRuntime> = AdeConfiguration().targetRepositories(properties).all.map { it.runtime }
        assertEquals(listOf(AgentRuntime(RuntimeType.JAVA, "ade-agent"), AgentRuntime(RuntimeType.NODE, "ade-agent-node"), AgentRuntime(RuntimeType.PYTHON, "my-python")), runtimes)
        val places: Map<RuntimeType, ContainerPlace> = AdeConfiguration().containerSettings(properties).places
        assertEquals(listOf("ade-gradle", "my-node", "ade-python"), RuntimeType.entries.map { places.getValue(it).volume })
        val compose: String = Path.of("docker/compose.yml").readText()
        RuntimeType.entries.forEach {
            val place: ContainerPlace = places.getValue(it)
            listOf("image: ${properties.container.imageOf(it)}\n", "    name: ${place.network}\n", "container_name: ${place.proxyHost}\n").forEach { text -> assertTrue(compose.contains(text), text) }
        }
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
