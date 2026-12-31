package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.ResourceType
import com.ade.storage.CodexLogins
import com.ade.storage.CommandLine
import com.ade.storage.testCodexToken
import com.ade.storage.writeTestCodexLogin
import com.sun.net.httpserver.HttpServer
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment

// 계정이 필요한 점검(GitHub, 자원)을 가짜 API와 이 컴퓨터의 git 저장소로 확인한다.
class AccountCheckTest(
    @param:TempDir private val temp: Path,
) {
    private val clock: Clock = Clock.fixed(Instant.parse("2027-01-10T00:00:00Z"), ZoneOffset.UTC)
    // "GET /path"마다 정해 둔 답. 없으면 404다.
    private val answers: MutableMap<String, Pair<Int, String>> = ConcurrentHashMap()
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val url = "http://127.0.0.1:${server.address.port}"
    private var tokenExpiration: String? = null

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            val service: String = exchange.requestURI.query?.takeIf { it.startsWith("service=") }?.let { "?$it" }.orEmpty()
            val key = "${exchange.requestMethod} ${exchange.requestURI.path}$service"
            requests += "$key ${exchange.requestHeaders.getFirst("Authorization") ?: exchange.requestHeaders.getFirst("x-api-key")}"
            val (status: Int, body: String) = answers[key] ?: (404 to "{}")
            tokenExpiration?.let { exchange.responseHeaders.add("github-authentication-token-expiration", it) }
            exchange.responseHeaders.add("Content-Type", if (service.isEmpty()) "application/json" else "application/x-git-upload-pack-advertisement")
            exchange.sendResponseHeaders(status, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        answers["GET /repos/octo/sample"] = 200 to """{"full_name":"octo/sample","archived":false}"""
        answers["GET /repos/octo/sample/issues"] = 200 to "[]"
        answers["POST /repos/octo/sample/pulls"] = 422 to "{}"
        answers["POST /repos/octo/sample/issues"] = 422 to "{}"
        answers["GET /repos/octo/sample/actions/runs"] = 200 to """{"workflow_runs":[{"id":7}]}"""
        answers["GET /repos/octo/sample/actions/runs/7/jobs"] = 200 to """{"jobs":[{"id":8,"conclusion":"skipped"},{"id":9,"conclusion":"success"}]}"""
        answers["GET /repos/octo/sample/actions/jobs/9/logs"] = 302 to ""

        val git = CommandLine("git", Duration.ofMinutes(1))
        val origin: Path = Files.createDirectories(temp.resolve("remote/octo/sample.git"))
        git.run(origin, "init", "--quiet", "--initial-branch=main")
        git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "--allow-empty", "-m", "first")
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("권한이 모두 있으면 통과하고, 저장소에 아무것도 만들지 않는다")
    fun acceptsRepository() {
        tokenExpiration = "2027-03-01 12:00:00 UTC"

        assertEquals(
            listOf("OK octo/sample: 이슈 읽기, main 받기, push, PR 열기를 할 수 있습니다.", "OK GitHub token은 2027-03-01까지 쓸 수 있습니다."),
            gitHub(),
        )
        assertEquals("main", CommandLine("git", Duration.ofMinutes(1)).run(temp.resolve("remote/octo/sample.git"), "branch", "--format=%(refname:short)").trim())
        assertTrue(requests.all { it.endsWith("Bearer github_pat_1") }, requests.toString())
    }

    @Test
    @DisplayName("모자란 권한을 모두 찾는다")
    fun findsMissingPermissions() {
        answers["GET /repos/octo/sample/issues"] = 403 to "{}"
        answers["POST /repos/octo/sample/pulls"] = 403 to "{}"
        answers["POST /repos/octo/sample/issues"] = 403 to "{}"

        assertEquals(
            listOf(
                "FAIL octo/sample의 이슈를 읽을 수 없습니다(403).", "FAIL octo/sample에 develop branch가 없습니다.", "FAIL octo/sample에 PR을 열 권한이 없습니다(403).",
                "WARN octo/sample의 이슈에 댓글을 달 권한이 없습니다(403). 이슈의 댓글로 맡기면 답을 받지 못합니다.",
            ),
            gitHub(baseBranch = "develop"),
        )
    }

    @Test
    @DisplayName("checks에 적은 폴더나 파일이 기준 브랜치에 없으면 알린다")
    fun findsMissingCheckPaths() {
        fun contents(path: String, status: Int, body: String) { answers["GET /repos/octo/sample/contents/$path"] = status to body }
        contents("libs/{공통}", 200, "[]")
        contents("build.gradle.kts", 200, """{"type":"file"}""")
        contents("versions.toml", 200, """{"type":"file"}""")
        contents("docs", 403, "{}")
        val checks: List<AdeProperties.Check> = listOf(
            AdeProperties.Check(listOf("libs/{공통}", "."), "./gradlew test"),
            AdeProperties.Check(listOf("ordr", "build.gradle.kts"), "./gradlew test", dependsOn = listOf("libs/{공통}", "libs/outbx", "versions.toml", "docs")),
        )

        assertEquals(
            listOf(
                "WARN octo/sample의 main에 없는 것이 checks에 있습니다: ordr, build.gradle.kts, libs/outbx. 이름이 틀렸으면 거기에 걸린 검증이 빠집니다.",
                "SKIPPED octo/sample의 checks에 적은 것이 있는지 확인하지 못했습니다: docs",
            ),
            gitHub(checks = checks).drop(1),
        )
    }

    @Test
    @DisplayName("CI의 로그를 읽을 권한이 없으면 알리고, 끝난 CI가 없으면 확인하지 못했다고 적는다")
    fun checksCiLogs() {
        val denied = "WARN octo/sample의 CI 로그를 읽을 권한이 없습니다. CI가 실패한 PR을 자동으로 수정하지 못합니다."
        answers["GET /repos/octo/sample/actions/jobs/9/logs"] = 403 to "{}"
        assertEquals(denied, gitHub().last())

        answers["GET /repos/octo/sample/actions/runs"] = 200 to """{"workflow_runs":[]}"""
        assertEquals("SKIPPED octo/sample에서 끝난 GitHub Actions를 찾지 못해 CI 로그를 읽을 수 있는지 확인하지 못했습니다.", gitHub().last())

        answers["GET /repos/octo/sample/actions/runs"] = 403 to "{}"
        assertEquals(denied, gitHub().last())
    }

    @Test
    @DisplayName("받을 수는 있지만 push할 수 없는 token을 찾는다")
    fun findsRejectedPush() {
        // GitHub처럼 받기의 첫 요청에는 branch의 목록으로 답하고, push의 첫 요청은 403으로 거절한다.
        fun line(text: String): String = "%04x".format(text.length + 4) + text
        answers["GET /octo/sample.git/info/refs?service=git-upload-pack"] =
            200 to line("# service=git-upload-pack\n") + "0000" + line("${"1".repeat(40)} refs/heads/main\u0000agent=test\n") + "0000"
        answers["GET /octo/sample.git/info/refs?service=git-receive-pack"] = 403 to "Write access to repository not granted."

        val found: String = gitHub(gitUrl = url).single()

        assertTrue(found.startsWith("FAIL octo/sample에 push할 수 없습니다"), found)
        assertTrue(found.contains("403"), found)
        // token은 환경 변수로만 넘긴다. git의 오류에 나오지 않는다.
        assertTrue("github_pat_1" !in found, found)
        assertTrue(requests.any { it.startsWith("GET /octo/sample.git/info/refs?service=git-receive-pack Basic ") }, requests.toString())
    }

    @Test
    @DisplayName("token이 거절됐거나, 저장소가 안 보이거나, 이름이 다르거나, 보관됐으면 이유를 구분한다")
    fun explainsRepositoryProblem() {
        fun problem(status: Int, body: String = "{}"): String {
            answers["GET /repos/octo/sample"] = status to body
            return gitHub().single()
        }

        assertTrue(problem(401).contains("token을 거절했습니다"))
        assertTrue(problem(404).contains("볼 수 없습니다(404)"))
        assertTrue(problem(301).contains("옮겨졌습니다"))
        assertTrue(problem(200, """{"full_name":"Octo/sample"}""").contains("이름이 다릅니다"))
        assertTrue(problem(200, """{"full_name":"octo/sample","archived":true}""").contains("보관된"))
    }

    @Test
    @DisplayName("곧 끝나는 token과 fine-grained가 아닌 token을 알린다. token이 없으면 건너뛴다")
    fun warnsAboutToken() {
        tokenExpiration = "2027-01-12 03:00:00 +0000"
        val found: List<String> = gitHub(token = "ghp_1")

        assertTrue(found.first().startsWith("WARN fine-grained token이 아닌"), found.toString())
        assertTrue(found.last().startsWith("WARN GitHub token은 2027-01-1"), found.toString())
        assertEquals(listOf("SKIPPED 쓸 수 있는 token이 없습니다."), gitHub(token = ""))
    }

    @Test
    @DisplayName("API key는 모델 목록으로 확인하고, 구독의 token은 어디에도 보내지 않는다")
    fun checksResources() {
        answers["GET /v1/models"] = 200 to "{}"
        val resources = listOf(
            resource("claude-main", ResourceType.CLAUDE_SUBSCRIPTION, "sk-ant-oat01-a"),
            resource("anthropic", ResourceType.ANTHROPIC_API_KEY, "sk-ant-api03-b"),
            resource("openai", ResourceType.OPENAI_API_KEY, "sk-c"),
        )

        assertEquals(listOf(Level.OK, Level.OK, Level.OK), resources(resources).map { it.level })
        assertEquals(listOf("GET /v1/models sk-ant-api03-b", "GET /v1/models Bearer sk-c"), requests)

        answers["GET /v1/models"] = 401 to "{}"
        assertEquals(listOf(Level.OK, Level.FAIL, Level.FAIL), resources(resources).map { it.level })
        answers["GET /v1/models"] = 403 to "{}"
        assertEquals(listOf(Level.OK, Level.WARN, Level.WARN), resources(resources).map { it.level })
    }

    @Test
    @DisplayName("구독의 token과 API key를 바꿔 적은 것을 보내지 않고 알아본다")
    fun findsSwappedCredentials() {
        val found: List<Finding> = resources(
            listOf(
                resource("subscription", ResourceType.CLAUDE_SUBSCRIPTION, "sk-ant-api03-a"),
                resource("key", ResourceType.ANTHROPIC_API_KEY, "sk-ant-oat01-b"),
                resource("openai", ResourceType.OPENAI_API_KEY, "sk-ant-oat01-c"),
                AdeProperties.Resource("unknown", ResourceType.CLAUDE_SUBSCRIPTION, "abc", lastDay = LocalDate.parse("2099-01-08")),
            ),
        )

        assertEquals(listOf(Level.FAIL, Level.FAIL, Level.FAIL, Level.WARN, Level.WARN), found.map { it.level })
        assertEquals("unknown: last-day는 더는 보지 않습니다. 2099-01-08 뒤에도 씁니다.", found.last().message)
        assertEquals(emptyList<String>(), requests)
    }

    @Test
    @DisplayName("ChatGPT 구독은 서버에서 로그인한 파일이 있는지만 본다. 요청을 보내지 않고 갱신하지도 않는다")
    fun checksCodexLogin() {
        val directory: Path = temp.resolve("codex-login")
        val file: Path = directory.resolve("auth.json")
        fun found(): List<String> = resources(listOf(AdeProperties.Resource("chatgpt", ResourceType.CODEX_SUBSCRIPTION, loginDirectory = directory))).map { "${it.level} ${it.message}" }

        assertEquals(listOf("FAIL chatgpt: ChatGPT 로그인이 없습니다. ${CodexLogins.LOGIN_AGAIN}"), found())

        writeTestCodexLogin(directory, testCodexToken(Instant.parse("2027-01-12T03:04:00Z")))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
        assertEquals(listOf("OK chatgpt: ChatGPT 로그인이 있습니다(접근 token 만료 2027-01-12 03:04, 실행할 때 갱신). 실제로 되는지는 여기서 확인하지 않습니다."), found())

        // 만료된 것은 실행할 때 갱신한다. 다른 사용자가 읽을 수 있으면 알린다.
        val before: String = Files.readString(writeTestCodexLogin(directory, testCodexToken(Instant.parse("2027-01-09T00:00:00Z"))))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        assertEquals(
            listOf(
                "WARN chatgpt: ChatGPT 로그인의 접근 token이 2027-01-09 00:00에 만료됐습니다. 실행할 때 갱신합니다.",
                "WARN chatgpt: token이 든 $file 파일을 이 컴퓨터의 다른 사용자도 읽을 수 있습니다.",
            ),
            found(),
        )
        assertEquals(before, Files.readString(file))
        assertEquals(emptyList<String>(), requests)
    }

    private fun resource(name: String, type: ResourceType, credential: String) = AdeProperties.Resource(name, type, credential, budgetUsd = BigDecimal.ONE)

    private fun resources(resources: List<AdeProperties.Resource>): List<Finding> =
        ResourceCheck(Settings(MockEnvironment(), AdeProperties(resources = resources, anthropic = AdeProperties.Anthropic(url))), openAiUrl = url, clock = clock).run()

    private fun gitHub(token: String = "github_pat_1", baseBranch: String = "main", checks: List<AdeProperties.Check> = emptyList(), gitUrl: String = temp.resolve("remote").toUri().toString().trimEnd('/')): List<String> {
        val properties = AdeProperties(
            repositories = listOf(AdeProperties.Repository("octo/sample", baseBranch, checks = checks)),
            github = AdeProperties.GitHub(apiUrl = url, gitUrl = gitUrl, token = token),
        )
        return GitHubCheck(Settings(MockEnvironment(), properties), clock).run().map { "${it.level} ${it.message}" }
    }
}
