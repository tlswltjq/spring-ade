package com.ade

import com.ade.domain.AgentContainers
import com.ade.storage.AgentLauncher
import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHub
import com.ade.storage.LocalLauncher
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.FileSystemUtils
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 접수부터 PR까지 서버의 코드를 그대로 쓴다. 바꾼 것은 넷이다.
// claude는 가짜 script, container는 바로 실행, GitHub API는 이 컴퓨터의 HTTP 서버, 대상 저장소는 임시 폴더의 git 저장소다.
@Tag("db")
@Import(MySqlTestConfiguration::class, EndToEndTest.LocalAgentConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EndToEndTest(
    @param:LocalServerPort private val port: Int,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json: JsonMapper = JsonMapper.builder().build()

    @Test
    @DisplayName("작업을 접수하면 agent가 고친 것을 검증하고 push해 PR을 열고, 쓴 token을 기록한다")
    fun opensPullRequest() {
        gitHub.issues[12] = "할 일\n\nfake-claude: success"

        val task: JsonNode = runToEnd(issue = 12)

        assertEquals("PR_OPENED ${FakeGitHub.PR_URL}/1", "${task["status"].asString()} ${task["prUrl"].asString()}", task.toString())
        assertEquals(200, task["attempts"][0]["usage"]["models"].single { it["model"].asString() == "some-model" }["inputTokens"].asInt())

        val branch = "ade/task-${task["id"].asString()}"
        val pullRequest: JsonNode = gitHub.pullRequests.single()
        assertEquals("$branch -> develop", "${pullRequest["head"].asString()} -> ${pullRequest["base"].asString()}")
        val body: String = pullRequest["body"].asString()
        listOf("이슈 #12", "- `.`에서 `test -s fake-claude.txt`", "입력 200, 출력 40", "fake-claude.txt를 고쳤다").forEach {
            assertTrue(it in body, "$it\n$body")
        }

        // 기준 branch의 commit 위에 commit 하나가 있고, agent가 고친 파일만 들었다.
        assertEquals("이슈 #12 작업|spring-ade", git.run(origin, "log", "-1", "--format=%s|%an", branch).trim())
        assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "$branch^"))
        assertEquals("fake-claude.txt", git.run(origin, "diff", "--name-only", "develop", branch).trim())
        assertFalse(root.resolve("ade/tasks/${task["id"].asString()}").exists())
        assertEquals(setOf<String?>("Bearer ${FakeGitHub.TOKEN}"), gitHub.authorizations)
    }

    @Test
    @DisplayName("agent가 고친 것이 없으면 push하지 않고 NO_CHANGES로 끝내며, 마지막 응답에서 이유를 볼 수 있다")
    fun endsWithoutChanges() {
        gitHub.issues[13] = "할 일\n\nfake-claude: no-changes"

        val task: JsonNode = runToEnd(issue = 13)

        assertEquals("NO_CHANGES", task["status"].asString(), task.toString())
        assertEquals("이미 되어 있어 바꿀 것이 없다", task["attempts"][0]["finalResponse"].asString())
        assertEquals("", git.run(origin, "branch", "--list", "ade/task-${task["id"].asString()}"))
    }

    // 접수하고 끝난 상태가 될 때까지 조회한다.
    private fun runToEnd(issue: Int): JsonNode {
        var task: JsonNode = send(
            HttpRequest.newBuilder(uri("/tasks")).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""{"repo":"octo/sample","issue":$issue}""")),
        )
        val deadline: Instant = Instant.now().plus(Duration.ofSeconds(30))
        while (task["status"].asString() in listOf("QUEUED", "RUNNING", "PUSHED")) {
            assertTrue(Instant.now().isBefore(deadline), "작업이 끝나지 않았다: $task")
            Thread.sleep(50)
            task = send(HttpRequest.newBuilder(uri("/tasks/${task["id"].asString()}")))
        }
        return task
    }

    private fun send(request: HttpRequest.Builder): JsonNode =
        json.readTree(http.send(request.build(), HttpResponse.BodyHandlers.ofString()).body())

    private fun uri(path: String): URI = URI("http://127.0.0.1:$port$path")

    @TestConfiguration(proxyBeanMethods = false)
    class LocalAgentConfiguration {
        @Bean
        @Primary
        fun localLauncher(): AgentLauncher = LocalLauncher()

        @Bean
        @Primary
        fun noContainers(): AgentContainers = object : AgentContainers {
            override fun verifyEnvironment() {}

            override fun removeAll(): Int = 0
        }
    }

    companion object {
        private val git = CommandLine("git", Duration.ofMinutes(1))
        private val root: Path = Files.createTempDirectory("ade-end-to-end")
        private val origin: Path = root.resolve("remote/octo/sample.git")
        private val gitHub = FakeGitHub()

        @JvmStatic
        @DynamicPropertySource
        fun settings(registry: DynamicPropertyRegistry) {
            Files.createDirectories(origin)
            origin.resolve("README.md").writeText("sample")
            listOf(
                listOf("init", "--quiet", "--initial-branch=develop"), listOf("add", "."),
                listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "first"),
            ).forEach { git.run(origin, *it.toTypedArray()) }
            mapOf(
                "ade.worker.enabled" to "true",
                "ade.worker.interval" to "50ms",
                "ade.workspace.root" to root.resolve("ade").toString(),
                "ade.github.api-url" to gitHub.url,
                "ade.github.git-url" to root.resolve("remote").toUri().toString().trimEnd('/'),
                "ade.github.token" to FakeGitHub.TOKEN,
                "ade.repositories[0].name" to "octo/sample",
                "ade.repositories[0].base-branch" to "develop",
                "ade.repositories[0].checks[0].paths[0]" to ".",
                "ade.repositories[0].checks[0].run" to "test -s fake-claude.txt",
            ).forEach { (name, value) -> registry.add(name) { value } }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            gitHub.close()
            FileSystemUtils.deleteRecursively(root)
        }
    }
}
