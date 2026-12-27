package com.ade.domain

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SetupProfilesTest {
    private val ours = AgentRuntime("ours", "install node")
    private val profiles = SetupProfiles(AgentRuntime("image"), mapOf("node-24" to ours), BuiltInSetups.on("image"))

    @Test
    @DisplayName("이름이 같으면 서버의 설정에 적은 것을 쓰고, 들어 있는 것은 이어 적으면 모두 설치하고 모든 주소를 연다")
    fun finds() {
        assertEquals(ours, profiles.find("node-24"))
        assertEquals(AgentRuntime("image"), profiles.find(null))
        assertEquals(AgentRuntime("image", "mise use --global java@temurin-17\nmise use --global maven@3.9.11"), profiles.find("java-17+maven-3.9"))
        val both: AgentRuntime? = profiles.find("java-17+node-24")
        assertEquals("mise use --global java@temurin-17\nmise use --global node@24", both?.setup)
        assertEquals(BuiltInSetups.DEFAULT_HOSTS + setOf("registry.npmjs.org", "registry.yarnpkg.com"), both?.allowedHosts)
        listOf("none", "java-17+none", "+", "java-17+", "java-17+rm -rf /", List(9) { "java-17" }.joinToString("+")).forEach { assertNull(profiles.find(it), it) }
    }

    @Test
    @DisplayName("들어 있는 환경이 여는 기본 주소는 모델 API를 뺀 proxy의 기본 목록과 같다")
    fun sharesDefaultHosts() {
        val file: List<String> = Files.readAllLines(Path.of("docker/proxy/allowed-hosts.txt")).filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(file.toSet() - setOf("api.anthropic.com", "api.openai.com"), BuiltInSetups.DEFAULT_HOSTS)
    }
}
