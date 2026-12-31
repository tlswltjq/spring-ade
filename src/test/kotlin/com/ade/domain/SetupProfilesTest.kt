package com.ade.domain

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SetupProfilesTest {
    private val ours = AgentRuntime("ours", "install node")
    private val profiles = SetupProfiles(AgentRuntime("image"), mapOf("node-24" to ours, "python-3.14" to AgentRuntime("image", "install python", setOf("pypi.example.com"))), BuiltInSetups.on("image"))

    @Test
    @DisplayName("이름이 같으면 서버의 설정에 적은 것을 쓰고, 이어 적으면 모두 설치하고 모든 주소를 연다. image가 다르면 함께 쓰지 않는다")
    fun finds() {
        assertEquals(ours, profiles.find("node-24"))
        assertEquals(AgentRuntime("image"), profiles.find(null))
        // Maven은 archive.apache.org가 아니라 Maven Central에서 받는다(#388).
        val maven = "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/{{ version }}/apache-maven-{{ version }}-bin.tar.gz"
        assertEquals(
            AgentRuntime("image", "mise use --global java@temurin-17\nmise use --global 'http:maven[url=$maven,checksum_url=$maven.sha512]@3.9.11'"),
            profiles.find("java-17+maven-3.9"),
        )
        val both: AgentRuntime? = profiles.find("java-17+go-1.25")
        assertEquals("mise use --global java@temurin-17\nmise use --global go@1.25", both?.setup)
        assertEquals(BuiltInSetups.DEFAULT_HOSTS + setOf("proxy.golang.org", "sum.golang.org"), both?.allowedHosts)
        assertEquals("install python", profiles.find("java-17+python-3.14")?.setup?.lines()?.last())
        listOf("java-17+node-24", "none", "java-17+none", "+", "java-17+", "java-17+rm -rf /", List(9) { "java-17" }.joinToString("+")).forEach { assertNull(profiles.find(it), it) }
    }

    @Test
    @DisplayName("들어 있는 환경이 여는 기본 주소는 모델 API를 뺀 proxy의 기본 목록과 같다")
    fun sharesDefaultHosts() {
        fun hosts(file: String): Set<String> = Files.readAllLines(Path.of("docker/proxy/$file")).filter { it.isNotBlank() && !it.startsWith("#") }.toSet()
        val models: Set<String> = hosts("model-hosts.txt")
        assertEquals(setOf("api.anthropic.com", "api.openai.com", "chatgpt.com"), models)
        assertEquals(hosts("allowed-hosts.txt") - models, BuiltInSetups.DEFAULT_HOSTS)
    }
}
