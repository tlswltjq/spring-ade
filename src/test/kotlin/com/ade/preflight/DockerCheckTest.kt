package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.ResourceType
import com.ade.domain.LocalProjectCatalog
import com.ade.domain.WorkspaceRoot
import com.ade.storage.CommandLine
import com.ade.storage.DockerAgentContainers
import com.ade.testContainerSettings
import com.ade.testRuntime
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment

// docker/compose.yml의 image와 proxy로 점검의 container를 실제로 띄운다.
@Tag("container")
class DockerCheckTest(
    @param:TempDir private val temp: Path,
) {
    private val docker = CommandLine("docker", Duration.ofMinutes(1))
    private val volume = "ade-test-${UUID.randomUUID()}"

    @AfterEach
    fun cleanUp() {
        // 저장소를 위해 만든 image, proxy, network와 그 volume.
        DockerAgentContainers(testContainerSettings(volume), LocalProjectCatalog(emptyList()), WorkspaceRoot(temp.resolve("ade"))).removeUnused()
        docker.run(temp, "volume", "ls", "--quiet", "--filter", "name=$volume").lines().filter { it.isNotBlank() }.forEach { docker.run(temp, "volume", "rm", "--force", it) }
    }

    @Test
    @DisplayName("준비된 환경은 통과하고, 띄운 container와 만든 파일을 남기지 않는다")
    fun acceptsPreparedEnvironment() {
        // 이 점검이 만들지 않은 것은 지우지 않는다.
        Files.createDirectories(temp.resolve("ade/containers/other"))

        // 자원마다 그 CLI를 확인하는지도 본다.
        val resources: List<AdeProperties.Resource> = listOf(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.OPENAI_API_KEY).map { AdeProperties.Resource("$it", it, "secret") }
        val repositories = listOf(
            AdeProperties.Repository("octo/java", "main"),
            AdeProperties.Repository("octo/web", "main", setup = "touch /opt/installed", allowedHosts = listOf("registry.npmjs.org")),
        )
        val properties = AdeProperties(repositories, resources, workspace = AdeProperties.Workspace(temp.resolve("ade")), container = container())

        val found: List<Finding> = DockerCheck(Settings(MockEnvironment(), properties)).run()

        assertEquals(emptyList<String>(), found.filter { it.level != Level.OK }.map { it.message })
        listOf("image ade-agent: Claude", "image ade-agent + touch /opt/installed: Claude", "Claude Code 2.", "Codex 0.", "(https://api.anthropic.com)", "(https://api.openai.com)").forEach { text -> assertTrue(found.any { it.message.contains(text) }, found.map { it.message }.toString()) }
        assertEquals("", docker.run(temp, "ps", "--all", "--quiet", "--filter", "name=ade-preflight-"))
        assertEquals(listOf("other"), temp.resolve("ade/containers").listDirectoryEntries().map { it.name })
    }

    @Test
    @DisplayName("설치하지 못한 저장소와, 확인하지 못한 것을 알린다")
    fun findsProblemsOfRepository() {
        val repositories = listOf(
            AdeProperties.Repository("octo/broken", "main", setup = "echo no such package; exit 7"),
            AdeProperties.Repository("octo/typo", "main", allowedHosts = listOf("no-such-host.invalid")),
        )
        val properties = AdeProperties(repositories, workspace = AdeProperties.Workspace(temp.resolve("ade")), container = container())

        val found: List<Finding> = DockerCheck(Settings(MockEnvironment(), properties)).run().filter { it.level != Level.OK }

        assertEquals(listOf(Level.FAIL, Level.WARN, Level.WARN), found.map { it.level }, found.map { it.message }.toString())
        listOf("exit 7\nno such package", "연결되지 않습니다: no-such-host.invalid", "이 저장소의 주소로 확인하지 못했습니다").forEachIndexed { index, text -> assertTrue(text in found[index].message, found[index].message) }
    }

    @Test
    @DisplayName("없는 image, 열린 network, 돌지 않는 proxy를 한꺼번에 알린다")
    fun findsEveryMissingPart() {
        val found: List<String> = failures(AdeProperties.Container(image = "ade-no-such-image", network = "bridge", proxyHost = "ade-no-such-proxy", gradleVolume = volume))

        assertEquals(3, found.size, found.toString())
        listOf("ade-no-such-image", "밖으로 열려 있다", "돌고 있지 않다").forEachIndexed { index, text -> assertTrue(found[index].contains(text), found[index]) }
    }

    @Test
    @DisplayName("막혀야 할 주소가 열려 있거나 열려야 할 주소가 막혀 있으면 실패한다")
    fun findsWrongRoutes() {
        val targets = ProbeTargets(listOf(AgentCli.CLAUDE.copy(url = "https://example.com")), denied = listOf("https://1.1.1.1", "https://services.gradle.org"))

        val found: List<String> = failures(targets = targets)

        assertEquals(listOf("proxy가 모델 API(https://example.com)를 막고 있습니다.", "agent의 container가 격리되지 않습니다. 열려 있는 것: 허용하지 않은 주소(proxy의 응답: 403 200)"), found)
    }

    @Test
    @DisplayName("proxy가 TLS에서 대는 이름을 보지 않으면 실패한다")
    fun findsProxyFooledByName() {
        val proxy = "$volume-proxy"
        val blind = "sed 's/^ssl_bump terminate all/ssl_bump splice all/' /etc/squid/squid.conf > /tmp/blind.conf && touch /tmp/extra-allowed-hosts.txt && exec squid -N -f /tmp/blind.conf"
        docker.run(temp, "run", "--detach", "--rm", "--name", proxy, "--network", "ade_outside", "--volumes-from", "ade-proxy", "--entrypoint", "sh", "ade-proxy", "-c", blind)
        try {
            docker.run(temp, "network", "connect", "ade-agent", proxy)
            // 켜진 뒤의 첫 요청을 받아 둔다.
            docker.run(temp, "exec", proxy, "bash", "-c", "for i in {1..50}; do healthy.sh 2> /dev/null && exit; sleep 0.2; done; exit 1")
            val root: Path = Files.createDirectories(temp.resolve("ade"))
            val containers = DockerAgentContainers(testContainerSettings(volume, proxy = proxy), LocalProjectCatalog(emptyList()), WorkspaceRoot(root))

            val found: List<String> = ContainerProbe(root, containers, 3306, ProbeTargets()).run(testRuntime()).filter { it.level == Level.FAIL }.map { it.message }

            assertEquals(listOf("agent의 container가 격리되지 않습니다. 열려 있는 것: 허용한 주소인 척한 다른 사이트"), found)
        } finally {
            docker.run(temp, "rm", "--force", proxy)
        }
    }

    @Test
    @DisplayName("proxy 없이 나가는 길과 이 컴퓨터로 가는 길이 열려 있으면 알아본다")
    fun findsOpenNetwork() {
        // Docker의 기본 network는 밖으로도, 이 컴퓨터로도 열려 있다. 그 앞의 점검은 이런 network를 거절하므로 바로 띄운다.
        val root: Path = Files.createDirectories(temp.resolve("ade"))
        val settings = testContainerSettings(volume, network = "bridge")
        val containers = DockerAgentContainers(settings, LocalProjectCatalog(emptyList()), WorkspaceRoot(root))
        val gateway: String = docker.run(temp, "network", "inspect", "bridge", "--format", "{{(index .IPAM.Config 0).Gateway}}").trim()

        val found: List<String> = ServerSocket(0).use { host ->
            ContainerProbe(root, containers, host.localPort, ProbeTargets(direct = "$gateway ${host.localPort}")).run(testRuntime())
                .filter { it.level == Level.FAIL }.map { it.message }
        }

        assertTrue(found.any { it.contains("proxy를 거치지 않는 인터넷, 이 컴퓨터의 DB($gateway") }, found.toString())
        assertTrue(found.contains("proxy가 답하지 않습니다."), found.toString())
    }

    @Test
    @DisplayName("테스트용 MySQL이 뜨지 않는 image는 주의로 알린다. 격리는 그대로 확인한다")
    fun warnsWithoutTestDatabase() {
        val image = "ade-test-${UUID.randomUUID()}"
        docker.run(Files.createDirectories(temp.resolve("image")).also { it.resolve("Dockerfile").writeText("FROM ade-agent\nENTRYPOINT []\n") }, "build", "--quiet", "--tag", image, ".")
        try {
            val containers = DockerAgentContainers(
                testContainerSettings(volume), LocalProjectCatalog(emptyList()), WorkspaceRoot(temp.resolve("ade")),
            )
            Files.createDirectories(temp.resolve("ade"))

            val found: List<Finding> = ContainerProbe(temp.resolve("ade"), containers, 3306, ProbeTargets()).run(testRuntime(image))

            assertTrue(found.single { it.level == Level.WARN }.message.contains("테스트용 MySQL이 뜨지 않습니다"), found.map { it.message }.toString())
            assertTrue(found.any { it.level == Level.OK && it.message == "허용한 주소 말고는 연결되지 않습니다." }, found.map { it.message }.toString())
        } finally {
            docker.run(temp, "image", "rm", "--force", image)
        }
    }

    private fun failures(container: AdeProperties.Container = container(), targets: ProbeTargets = ProbeTargets()): List<String> {
        val properties = AdeProperties(
            repositories = listOf(AdeProperties.Repository("octo/sample", "main")), workspace = AdeProperties.Workspace(temp.resolve("ade")), container = container,
        )
        return DockerCheck(Settings(MockEnvironment(), properties), targets).run().filter { it.level == Level.FAIL }.map { it.message }
    }

    private fun container() = AdeProperties.Container(gradleVolume = volume, memory = "1g")
}
