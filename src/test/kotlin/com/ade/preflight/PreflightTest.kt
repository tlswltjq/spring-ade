package com.ade.preflight

import com.ade.AdeProperties
import com.ade.domain.AdeMode
import com.ade.domain.AgentRuntime
import com.ade.domain.ResourceType
import com.ade.testRuntime
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.math.BigDecimal
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.io.path.createFile
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment

class PreflightTest(
    @param:TempDir private val temp: Path,
) {
    private val resource = AdeProperties.Resource("claude-main", ResourceType.CLAUDE_SUBSCRIPTION, "sk-ant-oat01-secret")
    private val repository = AdeProperties.Repository("octo/sample", "main", checks = listOf(AdeProperties.Check(listOf("."), "./gradlew test")))
    private val gitHub = AdeProperties.GitHub(token = "github_pat_secret")
    private val workspace = AdeProperties.Workspace(temp.resolve("ade"))

    @Test
    @DisplayName("맞게 적었으면 통과한다")
    fun acceptsSettings() {
        assertEquals(listOf("OK 저장소 1개, 자원 1개"), check(AdeProperties(listOf(repository), listOf(resource), defaultAgent = "agent", github = gitHub, workspace = workspace)))
    }

    @Test
    @DisplayName("저장소에 적은 설치 명령과 주소의 모양을 본다")
    fun checksRuntimeOfRepository() {
        fun failures(setup: String?, vararg hosts: String): List<String> = check(
            AdeProperties(
                listOf(AdeProperties.Repository("octo/sample", "main", setup = setup, allowedHosts = hosts.toList(), checks = repository.checks)),
                listOf(resource), defaultAgent = "agent", github = gitHub, workspace = workspace,
            ),
        ).filter { it.startsWith("FAIL") }

        assertEquals(emptyList<String>(), failures("mise use --global node@24\n", "registry.npmjs.org"))
        assertEquals(listOf("FAIL ade.repositories의 setup이 비어 있습니다."), failures(" "))
        assertEquals(
            listOf("FAIL ade.repositories의 allowed-hosts에는 registry.npmjs.org처럼 주소의 이름만 적습니다: https://pypi.org, .org, a.b c.d, a.b:8443, npm"),
            failures(null, "https://pypi.org", ".org", "a.b c.d", "registry.npmjs.org", "a.b:8443", "npm"),
        )
    }

    @Test
    @DisplayName("저장소마다 기본 에이전트를 적었으면 전체의 것은 없어도 된다")
    fun acceptsDefaultAgentOfEachRepository() {
        fun check(vararg agents: String?): List<String> = check(
            AdeProperties(
                agents.mapIndexed { index, agent -> AdeProperties.Repository("octo/r$index", "main", defaultAgent = agent, checks = repository.checks) },
                listOf(resource), github = gitHub, workspace = workspace,
            ),
        )

        assertEquals(listOf("OK 저장소 2개, 자원 1개"), check("web", "tool"))
        assertEquals(listOf("WARN ade.default-agent가 없습니다. 작업을 맡길 때마다 agent를 적어야 합니다."), check("web", " "))
    }

    @Test
    @DisplayName("비었거나 잘못 적은 것을 처음에서 멈추지 않고 모두 찾는다")
    fun findsEveryProblem() {
        val found: List<String> = check(
            AdeProperties(
                repositories = listOf(AdeProperties.Repository("", "main"), AdeProperties.Repository("sample", "main"), AdeProperties.Repository("octo/other", "main")),
                resources = listOf(
                    AdeProperties.Resource("claude-main", ResourceType.CLAUDE_SUBSCRIPTION, ""),
                    AdeProperties.Resource("key", ResourceType.ANTHROPIC_API_KEY, "wrapped\ntoken", budgetUsd = BigDecimal.ONE),
                    AdeProperties.Resource("no-budget", ResourceType.ANTHROPIC_API_KEY, "key"),
                    AdeProperties.Resource("chatgpt", ResourceType.CODEX_SUBSCRIPTION, "token-in-settings", loginDirectory = Path.of("relative/login")),
                    AdeProperties.Resource("openai", ResourceType.OPENAI_API_KEY, loginDirectory = Path.of("/home/ade/codex-login"), budgetUsd = BigDecimal.ONE),
                ),
                github = AdeProperties.GitHub(token = " "),
                workspace = workspace,
            ),
        )

        assertEquals(
            listOf(
                "FAIL ade.repositories의 name이 비어 있습니다.",
                "FAIL 저장소의 이름이 owner/name 모양이 아닙니다: sample",
                "WARN octo/other에 checks가 없습니다. 검증 없이 PR을 엽니다.",
                "FAIL 자원 claude-main의 credential이 비어 있습니다.",
                "FAIL 자원 key의 credential에 빈칸, 줄바꿈이나 쓸 수 없는 글자가 있습니다.",
                "FAIL 자원 no-budget: API key에는 0보다 큰 budget-usd를 적어야 합니다.",
                "FAIL 자원 chatgpt: codex-subscription에는 credential을 적지 않습니다. 서버에서 로그인한 폴더를 login-directory에 적습니다.",
                "FAIL 자원 openai: login-directory는 codex-subscription에만 적습니다.",
                "FAIL ade.github.token을 적어야 합니다. 작업을 접수만 하려면 ade.worker.enabled를 false로 둡니다.",
                "WARN ade.default-agent가 없습니다. 작업을 맡길 때마다 agent를 적어야 합니다.",
            ),
            found,
        )
    }

    @Test
    @DisplayName("app 모드에서는 저장소와 GitHub의 token 대신 로그인의 설정을 본다. 비밀은 가린다")
    fun checksLoginInAppMode() {
        fun failures(app: AdeProperties.App): List<String> =
            check(AdeProperties(resources = listOf(resource), defaultAgent = "agent", workspace = workspace, mode = AdeMode.APP, app = app)).filter { "ade.app.id" !in it && "private-key" !in it }

        assertEquals(listOf("ade.app.base-url", "ade.app.client-id", "ade.app.operator-id", "ade.app.slug"), failures(AdeProperties.App()).map { it.removePrefix("FAIL ").takeWhile { char -> char in 'a'..'z' || char in ".-" } })
        val app = AdeProperties.App("https://ade.example.com", slug = "my-ade", clientId = "client", clientSecret = "client-secret", webhookSecret = "webhook-secret", operatorId = 1)
        assertEquals(emptyList<String>(), failures(app).filter { it.startsWith("FAIL") })
        assertEquals(listOf("client-secret", "webhook-secret"), AdeProperties(app = app).secrets)
    }

    @Test
    @DisplayName("하나씩은 맞지만 함께 쓸 수 없는 것도 찾는다")
    fun findsConflicts() {
        val found: List<String> = check(
            AdeProperties(listOf(repository, repository), listOf(resource, AdeProperties.Resource("second", ResourceType.CLAUDE_SUBSCRIPTION, "token")), defaultAgent = "agent", github = gitHub, workspace = workspace),
        )

        assertEquals(listOf("FAIL ade.repositories에 같은 저장소가 두 번 있습니다.", "FAIL 같은 type의 자원은 하나만 등록할 수 있습니다: claude-main, second"), found)
    }

    @Test
    @DisplayName("주의할 것이 있어도 함께 쓸 수 없는 것을 찾는다")
    fun findsConflictsBesideWarnings() {
        val unchecked = AdeProperties.Repository("octo/sample", "main")
        val found: List<String> = check(
            AdeProperties(listOf(unchecked, unchecked), listOf(resource), defaultAgent = "agent", github = gitHub, workspace = workspace, worker = AdeProperties.Worker(maxInterruptions = 0)),
        )

        assertEquals(listOf("WARN", "WARN", "FAIL", "FAIL"), found.map { it.substringBefore(" ") }, found.toString())
        assertTrue(found[2].contains("같은 저장소가 두 번"), found[2])
    }

    @Test
    @DisplayName("서버가 뜨지 못하는 worker의 설정을 모두 찾는다")
    fun findsWorkerSettingsServerRejects() {
        val settings: Settings = load("ade:\n  worker:\n    max-fixes: -1\n    max-questions: -1\n    task-budget-usd: 0\n    interval: secret-1\n    pull-request-interval: 0s\n    initial-delay: 5s\n  metrics:\n    interval: 1분\n")

        val found: List<String> = SettingsCheck(settings, temp).run().filter { it.level == Level.FAIL }.map { it.message }

        // 앞의 것은 적지 않은 저장소와 자원, token이다.
        assertEquals(
            listOf(
                "ade.worker.max-fixes는 0 이상이어야 합니다.",
                "ade.worker.max-questions는 0 이상이어야 합니다.",
                "ade.worker.task-budget-usd는 0.01 이상이어야 합니다.",
                "ade.worker.interval이 0보다 큰 시간이 아닙니다.",
                "ade.worker.pull-request-interval이 0보다 큰 시간이 아닙니다.",
                "ade.metrics.interval이 0보다 큰 시간이 아닙니다.",
            ),
            found.takeLast(6),
        )

        // 값을 비우면 기본값이 되지 않는다. 서버가 시간으로 읽지 못한다. 1m30s는 worker.interval만 받지 않는다.
        val others: Settings = load("ade:\n  worker:\n    interval: 1m30s\n    pull-request-interval: 1m30s\n  metrics:\n    interval:\n")
        assertEquals(
            listOf("ade.worker.interval이 0보다 큰 시간이 아닙니다.", "ade.metrics.interval이 0보다 큰 시간이 아닙니다."),
            SettingsCheck(others, temp).run().map { it.message }.filter { "interval" in it },
        )
    }

    @Test
    @DisplayName("단위 없이 적은 시간과 크기를 모두 알려 주고 적는 예를 보인다. 같은 설정을 두 번 말하지 않는다")
    fun findsUnitlessSettings() {
        val settings: Settings = load("ade:\n  worker:\n    outage-limit: 2\n    interval: -5\n    initial-delay: 0\n    min-free-disk: 5\n    pull-request-interval: 1m\n")

        val found: List<Finding> = SettingsCheck(settings, temp).run().filter { "단위" in it.message || "시간이 아닙니다" in it.message }

        assertEquals(listOf("interval", "min-free-disk", "outage-limit").map { "ade.worker.${it}에 단위를 적지 않았습니다." }, found.map { it.message })
        assertTrue(found.all { it.level == Level.FAIL } && "2h" in found.last().fix.orEmpty() && "5GB" in found[1].fix.orEmpty(), found.map { it.fix }.toString())
    }

    @Test
    @DisplayName("요청을 받을 port를 이미 쓰고 있으면 알린다. 서버를 켠 채로 점검한 것일 수 있어 실패로 보지 않는다")
    fun warnsAboutUsedPort() {
        fun portOf(port: String): Finding? = MachineCheck(Settings(MockEnvironment().withProperty("server.port", port), AdeProperties()), temp).run().singleOrNull { "port" in it.message }
        val used: Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
            val finding: Finding = checkNotNull(portOf(socket.localPort.toString()))
            assertEquals(Level.WARN, finding.level)
            assertTrue("${socket.localPort}" in finding.message && "server.port" in finding.fix.orEmpty(), finding.message)
            socket.localPort
        }
        assertEquals(Level.OK, portOf(used.toString())?.level)
        assertEquals(Level.FAIL, portOf("secret-1")?.also { assertFalse("secret-1" in it.message) }?.level)
        assertEquals(null, portOf("0"))
    }

    @Test
    @DisplayName("서버가 읽지 않는 이름을 모두 알려 준다. 값은 보여 주지 않는다")
    fun findsUnknownNames() {
        val settings: Settings = load("ade:\n  worker:\n    interval: 1s\n    max-fixs: 0\n  github:\n    tokn: secret-1\n")

        val found: List<String> = SettingsCheck(settings, temp).run().filter { it.level == Level.FAIL }.map { it.message }

        assertEquals(listOf("모르는 설정입니다: ade.github.tokn", "모르는 설정입니다: ade.worker.max-fixs"), found.takeLast(2))
        assertFalse(found.any { "secret-1" in it || "interval" in it }, found.toString())
    }

    @Test
    @DisplayName("깨진 설정 파일로 실행해도 화면에 그 내용이 나오지 않는다")
    fun printsNothingFromBrokenFile() {
        temp.resolve("ade-local.yml").writeText("ade:\n  github:\n    token: [github_pat_DUMMY\n  resources: x\n")
        val output: Path = temp.resolve("output.txt")

        // 로그 설정까지 실제와 같게, 그 폴더에서 별도의 process로 실행한다.
        val process: Process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Dstdout.encoding=UTF-8", "-cp", System.getProperty("java.class.path"), "com.ade.preflight.PreflightKt",
        ).directory(temp.toFile()).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        assertTrue(process.waitFor(1, TimeUnit.MINUTES))

        assertEquals(1, process.exitValue())
        assertTrue(output.readText().contains("ade-local.yml을 읽지 못했습니다"), output.readText())
        assertFalse(output.readText().contains("DUMMY"), output.readText())
    }

    @Test
    @DisplayName("설정 파일을 다른 사용자가 읽을 수 있으면 알린다")
    fun warnsAboutOpenFile() {
        temp.resolve("ade-local.yml").createFile().setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))

        val found: List<String> = SettingsCheck(Settings(MockEnvironment(), AdeProperties()), temp).run().map { it.message }

        assertTrue(found.first().contains("다른 사용자도 읽을 수 있습니다"), found.toString())
    }

    @Test
    @DisplayName("설정 파일을 읽지 못한 이유에 적은 값을 보여 주지 않는다")
    fun hidesValuesOfBrokenFile() {
        val broken: Settings = load("ade:\n  github:\n    token: secret-1\n   resources: [secret-2\n")
        assertTrue(broken.problem!!.message.contains("4번째 줄"), broken.problem.message)

        // token을 다른 자리에 적었다.
        val misplaced: Settings = load("ade:\n  resources:\n    - name: a\n      type: secret-1\n      credential: x\n")
        assertTrue(misplaced.problem!!.message.contains("ade.resources[0].type"), misplaced.problem.message)

        val circular: Settings = load("spring:\n  datasource:\n    password: \"\${spring.datasource.password}secret-1\"\n")
        assertFalse(circular.isLoaded)

        listOf(broken, misplaced, circular).forEach { assertFalse(it.problem!!.message.contains("secret"), it.problem.message) }
    }

    @Test
    @DisplayName("서버와 같은 기본값을 읽고, 다른 표기로 적은 이름도 찾는다")
    fun loadsServerSettings() {
        assertEquals("root", load("spring:\n  datasource:\n    user-name: root\n").environment.getProperty("spring.datasource.username"))

        val settings: Settings = load("ade:\n  worker:\n    concurrency: 3\n")

        assertEquals(null, settings.problem)
        assertEquals(3, settings.properties.worker.concurrency)
        // 실행 위치의 ade-local.yml에 적지 않을 값으로 본다.
        assertEquals("spring-ade", settings.environment.getProperty("spring.application.name"))
        assertTrue(settings.properties.workspace != null)
    }

    @Test
    @DisplayName("모든 항목을 적고, 하나라도 실패하면 실패로 끝낸다. 인증 정보는 가린다")
    fun reportsEverything() {
        val bytes = ByteArrayOutputStream()

        val passed: Boolean = report(
            listOf(
                "첫째" to { listOf(ok("됨"), warn("설명 s3cret-value", "고친다"), skipped("못 봄")) },
                "둘째" to { error("header s3cret-value") },
                "셋째" to { listOf(fail("안 됨", "한 줄\n두 줄")) },
            ),
            listOf("s3cret-value"), PrintStream(bytes, true, Charsets.UTF_8),
        )

        val output: String = bytes.toString(Charsets.UTF_8)
        assertFalse(passed)
        assertFalse(output.contains("s3cret-value"), output)
        listOf("[통과] 됨", "[주의] 설명 ***", "[건너뜀] 못 봄", "header ***", "[실패] 안 됨", "2개를 고친 뒤").forEach { assertTrue(output.contains(it), output) }
        assertTrue(report(listOf("첫째" to { listOf(warn("주의")) }), emptyList(), PrintStream(bytes)))
    }

    @Test
    @DisplayName("파일 이름의 문자 집합과 작업 폴더를 확인한다")
    fun checksMachine() {
        val good = AdeProperties(workspace = workspace)
        // 폴더를 만들 자리에 파일이 있다.
        val bad = AdeProperties(workspace = AdeProperties.Workspace(temp.resolve("file").createFile().resolve("ade")))
        fun failures(properties: AdeProperties, encoding: String): List<String> =
            MachineCheck(Settings(MockEnvironment(), properties), temp, encoding).run().filter { it.level == Level.FAIL }.map { it.message.substringBefore(":") }

        assertEquals(emptyList<String>(), failures(good, "UTF-8"))
        assertEquals(listOf("파일 이름의 문자 집합이 UTF-8이 아닙니다", "작업 폴더에 쓸 수 없습니다"), failures(bad, "ANSI_X3.4-1968"))
    }

    @Test
    @DisplayName("오래된 git을 가려내고, docker가 받는 memory의 표기를 읽는다")
    fun readsVersionsAndSizes() {
        assertEquals(
            listOf(false, true, true, true, false),
            listOf("git version 2.30.9", "git version 2.31.0", "git version 2.43.0", "git version 3.0.1", "?").map { MachineCheck.isSupportedGit(it) },
        )
        assertEquals(
            listOf(4L shl 30, 3L shl 29, 6L shl 30, 512L shl 20, 100L, null),
            listOf("4g", "1.5g", "6GB", "512m", "100", "많이").map { DockerCheck.bytes(it) },
        )
    }

    @Test
    @DisplayName("container가 적지 않은 값은 통과로 보지 않는다")
    fun distrustsMissingValues() {
        val good = mapOf("version.claude" to "2.1", "version.codex" to "codex-cli 0.1", "git" to "?? created.txt", "cache" to "ok", "allowed.https://api.anthropic.com" to "200 404", "allowed.https://api.openai.com" to "200 421", "denied" to "403 403", "behind" to "200 200", "disguised" to "200 000", "direct" to "closed", "host" to "closed", "socket" to "none")
        val disguise: Disguise? = Disguise.of(testRuntime())
        fun findings(values: Map<String, String>, disguise: Disguise?): List<Finding> {
            temp.resolve("created.txt").writeText("from container\n")
            return ProbeResult("ade-agent", "ade-proxy", disguise, listOf(AgentCli.CLAUDE, AgentCli.CODEX), values, temp).findings()
        }
        fun failures(values: Map<String, String>): List<String> {
            return findings(values, disguise).filter { it.level == Level.FAIL }.map { it.message }
        }

        assertEquals(emptyList<String>(), failures(good))
        good.keys.forEach { assertEquals(1, failures(good - it).size, it) }
        assertTrue(failures(good + ("socket" to "exists")).single().endsWith("열려 있는 것: Docker socket"))
        assertTrue(failures(good + ("denied" to "403 503")).single().contains("격리되지 않습니다"))
        assertTrue(failures(good + ("denied" to "403 000")).single().contains("확인하지 못했습니다"))
        assertTrue(failures(good + ("disguised" to "200 200")).single().endsWith("열려 있는 것: 허용한 주소인 척한 다른 사이트"))
        // 그 저장소의 주소로는 볼 수 없는 것도 통과로 적지 않는다. DB는 이 값들에 없어 늘 주의다.
        assertEquals(listOf(1, 2), listOf(disguise, Disguise.of(AgentRuntime("image", allowedHosts = setOf("proxy.golang.org")))).map { type -> findings(good, type).count { it.level == Level.WARN } })
        // 인터넷이 안 되면 proxy가 200으로 답해도 통과가 아니다.
        assertTrue(failures(good + ("behind" to "200 000")).single().contains("확인하지 못했습니다"))
        assertTrue(failures(good + ("allowed.https://api.anthropic.com" to "200 000")).single().contains("연결하지 못했습니다"))
        assertTrue(failures(good + ("allowed.https://api.anthropic.com" to "403 000")).single().contains("막고 있습니다"))

        // Codex를 API key와 ChatGPT 구독으로 함께 쓰면 부르는 곳을 따로 본다. CLI는 한 번만 적는다.
        temp.resolve("created.txt").writeText("from container\n")
        val both: List<Finding> = ProbeResult("ade-agent", "ade-proxy", disguise, listOf(AgentCli.CODEX_CHATGPT, AgentCli.CODEX), good + ("allowed.https://chatgpt.com" to "403 000"), temp).findings()
        assertEquals(listOf("proxy가 모델 API(https://chatgpt.com)를 막고 있습니다."), both.filter { it.level == Level.FAIL }.map { it.message })
        assertEquals(1, both.count { "Codex 0.1" in it.message })
    }

    @Test
    @DisplayName("적어 둔 자원으로 돌릴 수 있는 CLI만 확인한다")
    fun choosesClisFromResources() {
        fun clis(vararg types: ResourceType): List<AgentCli> = DockerCheck.clis(types.map { AdeProperties.Resource("name", it, "secret") })

        assertEquals(listOf(AgentCli.CLAUDE), clis())
        assertEquals(listOf(AgentCli.CLAUDE), clis(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.ANTHROPIC_API_KEY))
        assertEquals(listOf(AgentCli.CODEX), clis(ResourceType.OPENAI_API_KEY))
        assertEquals(listOf(AgentCli.CLAUDE, AgentCli.CODEX), clis(ResourceType.CLAUDE_SUBSCRIPTION, ResourceType.OPENAI_API_KEY))
        assertEquals(listOf(AgentCli.CODEX_CHATGPT, AgentCli.CODEX), clis(ResourceType.CODEX_SUBSCRIPTION, ResourceType.OPENAI_API_KEY))
    }

    private fun check(properties: AdeProperties): List<String> {
        temp.resolve("ade-local.yml").toFile().createNewFile()
        temp.resolve("ade-local.yml").setPosixFilePermissions(PosixFilePermissions.fromString("rw-------"))
        return SettingsCheck(Settings(MockEnvironment(), properties), temp).run().map { "${it.level} ${it.message}" }
    }

    private fun load(yaml: String): Settings {
        val file: Path = temp.resolve("extra.yml").apply { writeText(yaml) }
        return Settings.load(temp, "--spring.config.additional-location=${file.toUri()}")
    }
}
