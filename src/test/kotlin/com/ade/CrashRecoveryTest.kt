package com.ade

import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHub
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// 서버 process를 임의의 순간에 강제로 끝내고(SIGKILL) 다시 켜기를 되풀이한다. 서버, git, container, MySQL은 진짜다.
// 가짜는 claude(ade-agent image에 가짜 script를 넣는다)와 GitHub API(이 테스트가 답한다), 대상 저장소(임시 폴더)다.
@Tag("crash")
class CrashRecoveryTest(
    // 서버가 실패했을 때 볼 수 있게 남긴다.
    @param:TempDir(cleanup = CleanupMode.ON_SUCCESS) private val root: Path,
) {
    private val kills: Int = System.getProperty("ade.crash.kills").toInt()
    private val name: String = "ade-crash-${UUID.randomUUID()}"
    private val docker = CommandLine("docker", Duration.ofMinutes(5))
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val origin: Path = Files.createDirectories(root.resolve("remote/octo/sample.git"))
    private val ade: Path = Files.createDirectories(root.resolve("ade"))
    private val log: File = root.resolve("server.log").toFile()
    private val gitHub = FakeGitHub()
    private val mysql: MySQLContainer = MySQLContainer("mysql:8.4").apply { start() }
    private val jdbcClient: JdbcClient = JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, mysql.username, mysql.password))
    private val http: HttpClient = HttpClient.newHttpClient()

    private var server: Process? = null
    private var port = 0
    private var startedAt: Instant = Instant.EPOCH
    private var issues = 0
    private val canceled: MutableSet<String> = mutableSetOf()

    @AfterEach
    fun cleanUp() {
        server?.destroyForcibly()?.waitFor()
        containers().forEach { docker.run(root, "rm", "--force", it) }
        docker.run(root, "volume", "rm", "--force", *listOf(name, "$name-2", "$name-3").flatMap { listOf("$it-caches", "$it-wrapper") }.toTypedArray())
        docker.run(root, "image", "rm", "--force", name)
        gitHub.close()
        mysql.stop()
    }

    @Test
    @DisplayName("서버를 임의의 순간에 강제로 끝내고 다시 켜도, 작업마다 PR이 하나 열리고 남는 것이 없다")
    fun finishesEveryTaskOnce() {
        createImage()
        createOrigin()
        // PR을 늦게 만들거나, 만들고도 늦게 답하거나, 답하지 않고 끊는다.
        gitHub.beforeOpen = { if (Random.nextInt(4) == 0) Thread.sleep(Random.nextLong(3000)) }
        gitHub.afterOpen = {
            if (Random.nextInt(4) == 0) Thread.sleep(Random.nextLong(3000))
            Random.nextInt(5) != 0
        }

        val stages = sortedMapOf<String, Int>()
        val recoveries: MutableList<Long> = mutableListOf()
        // 지난번에 끊긴 작업과 그 상태.
        var cut: Cut? = null
        // schema는 죽이기 전에 만들어 둔다. MySQL은 하다 만 migration을 되돌리지 못해, 그때 죽으면 사람이 고쳐야 한다.
        start()
        waitUntilUp()
        registerAgent()
        kill(withChildren = true)
        repeat(kills) { round ->
            start()
            // 가끔은 서버가 다 뜨기 전에 죽인다.
            if (Random.nextInt(10) == 0) {
                Thread.sleep(Random.nextLong(3000))
            } else {
                waitUntilUp()
                while (active() < 5) submit()
                val deadline: Instant = Instant.now().plusMillis(Random.nextLong(5000))
                while (Instant.now().isBefore(deadline)) {
                    if (cut?.let { isResumed(it) } == true) {
                        recoveries += Duration.between(startedAt, Instant.now()).toMillis()
                        cut = null
                    }
                    Thread.sleep(20)
                }
                if (Random.nextInt(10) == 0) cancelRunning()
            }
            // 서버만 죽이기도 하고, 서버가 띄운 git과 docker 명령까지 죽이기도 한다.
            kill(withChildren = Random.nextBoolean())
            cut = findCut()
            stages.merge(cut?.stage ?: "작업 없음", 1, Int::plus)
            println("${round + 1}/$kills: ${cut?.stage ?: "작업 없음"}")
        }

        start()
        waitUntilUp()
        waitUntil(Duration.ofMinutes(5), "작업이 모두 끝나지 않았다") { active() == 0 }
        report(stages, recoveries.sorted())
        verify()
    }

    private fun verify() {
        val tasks: List<List<String>> = rows("select concat_ws('|', id, status, ifnull(pr_url, '-'), ifnull(failure_reason, '-')) from task order by created_at")
        for ((id: String, status: String, prUrl: String, reason: String) in tasks) {
            val opened: List<Int> = gitHub.pullRequests.indices.filter { gitHub.pullRequests[it]["head"].asString() == "ade/task-$id" }
            if (id in canceled) {
                assertEquals("CANCELED 0", "$status ${opened.size}", id)
                continue
            }
            assertEquals("PR_OPENED - 1", "$status $reason ${opened.size}", id)
            assertEquals("${FakeGitHub.PR_URL}/${opened.single() + 1}", prUrl)
            // 끊긴 agent가 하다 만 파일이 섞이지 않았다. 기준 branch 위에 commit 하나만 있다.
            assertEquals("fake-claude가 고쳤다", git.run(origin, "show", "ade/task-$id:fake-claude.txt").trim())
            assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "ade/task-$id^"))
        }
        // agent가 끝난 작업에 agent를 다시 실행하지 않았다.
        assertEquals(emptyList<List<String>>(), rows("select task_id from task_attempt where status = 'SUCCEEDED' group by task_id having count(*) > 1"))
        // agent가 끝난 뒤에 취소한 작업의 것만 남는다. 다시 맡기면 쓴다.
        val usable: Set<String> = rows("select t.id from task t join task_attempt a on a.task_id = t.id where t.status = 'CANCELED' and a.status = 'SUCCEEDED'")
            .map { it.single() }.toSet()
        // 서버는 끝난 상태를 저장한 뒤에 지운다.
        waitUntil(Duration.ofSeconds(10), "container나 작업 공간이 남았다") {
            containers().isEmpty() && (files("tasks") + files("git")).toSet() == usable && files("partial").isEmpty()
        }
    }

    private fun report(stages: Map<String, Int>, recoveries: List<Long>) {
        println("강제 종료 ${kills}번, 작업 ${rows("select id from task").size}개(취소 ${canceled.size}개), PR ${gitHub.pullRequests.size}개, agent 실행 ${rows("select id from task_attempt").size}번")
        stages.forEach { (stage, count) -> println("  $stage: ${count}번") }
        println(
            "서버를 켜고 끊긴 작업을 다시 시작하기까지(${recoveries.size}번): " +
                "중앙값 ${recoveries.getOrNull(recoveries.size / 2)}ms, 최대 ${recoveries.lastOrNull()}ms",
        )
    }

    private class Cut(val id: String, val stage: String)

    // 서버가 죽을 때 하던 작업 가운데 가장 오래된 것.
    private fun findCut(): Cut? = rows(
        "select concat_ws('|', t.id, t.status, t.cancel_state, ifnull((select a.status from task_attempt a where a.task_id = t.id " +
            "order by a.attempt_number desc limit 1), '-')) from task t where t.status in ('RUNNING', 'PUSHED') order by t.status desc, t.created_at",
    ).firstOrNull()?.let { (id, status, cancel, attempt) ->
        val stage: String = when {
            cancel == "REQUESTED" -> "취소하는 중"
            status == "PUSHED" -> "PR을 여는 중"
            cancel == "CLOSED" -> "push하는 중"
            attempt == "SUCCEEDED" -> "검증하는 중"
            else -> "agent를 준비하거나 실행하는 중"
        }
        Cut(id, stage)
    }

    // 다시 켠 서버가 그 작업을 꺼냈거나 끝냈다.
    private fun isResumed(cut: Cut): Boolean = jdbcClient
        .sql("select count(*) from task where id = ? and updated_at > ? and status not in ('QUEUED', 'PUSHED')")
        .params(cut.id, LocalDateTime.ofInstant(startedAt, ZoneOffset.UTC)).query(Int::class.java).single() == 1

    private fun active(): Int = rows("select id from task where active = 1").size

    private fun submit() {
        val issue: Int = ++issues
        gitHub.issues[issue] = "할 일\n\nfake-claude: works"
        assertEquals(201, post("/tasks", """{"repo":"octo/sample","issue":$issue}""").statusCode())
    }

    private fun registerAgent() {
        val request = HttpRequest.newBuilder(uri("/agents/crash")).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString("""{"model":"some-model","resources":["crash"]}""")).build()
        assertEquals(200, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    private fun cancelRunning() {
        val id: String = rows("select id from task where status = 'RUNNING'").firstOrNull()?.single() ?: return
        // push를 시작했거나 끝났으면 409다.
        if (post("/tasks/$id/cancel").statusCode() in 200..299) canceled += id
    }

    private fun start() {
        port = ServerSocket(0).use { it.localPort }
        val settings: Map<String, String> = mapOf(
            "server.port" to "$port",
            "spring.datasource.url" to mysql.jdbcUrl,
            "spring.datasource.username" to mysql.username,
            "spring.datasource.password" to mysql.password,
            "ade.worker.interval" to "50ms",
            "ade.worker.concurrency" to "$WORKERS",
            // 이 테스트는 같은 작업을 몇 번이든 끊는다.
            "ade.worker.max-interruptions" to "1000000",
            "ade.workspace.root" to "$ade",
            "ade.container.image" to name,
            "ade.container.gradle-volume" to name,
            "ade.default-agent" to "crash",
            "ade.resources[0].name" to "crash",
            "ade.resources[0].type" to "anthropic-api-key",
            "ade.resources[0].concurrency" to "$WORKERS",
            // 끊긴 시도마다 예약한 금액이 빠진다.
            "ade.resources[0].budget-usd" to "1000000",
            "ade.resources[0].credential" to "crash-test-credential",
            "ade.github.api-url" to gitHub.url,
            "ade.github.git-url" to root.resolve("remote").toUri().toString().trimEnd('/'),
            "ade.github.token" to FakeGitHub.TOKEN,
            "ade.repositories[0].name" to "octo/sample",
            "ade.repositories[0].base-branch" to "develop",
            "ade.repositories[0].checks[0].paths[0]" to ".",
            "ade.repositories[0].checks[0].run" to "sleep 0.5; test -s fake-claude.txt",
        )
        startedAt = Instant.now()
        server = ProcessBuilder(
            listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-XX:TieredStopAtLevel=1", "-Xmx512m") +
                listOf("-cp", System.getProperty("ade.crash.server"), "com.ade.AdeApplicationKt") + settings.map { (key, value) -> "--$key=$value" },
        ).directory(root.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
    }

    private fun kill(withChildren: Boolean) {
        val process: Process = checkNotNull(server)
        val children: List<ProcessHandle> = if (withChildren) process.descendants().toList() else emptyList()
        process.destroyForcibly()
        children.forEach { it.destroyForcibly() }
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        server = null
    }

    private fun waitUntilUp() = waitUntil(Duration.ofMinutes(1), "서버가 뜨지 않았다") {
        check(checkNotNull(server).isAlive) { "서버가 시작하다 멈췄다. ${log.path}" }
        try {
            http.send(HttpRequest.newBuilder(uri("/actuator/health")).build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200
        } catch (e: IOException) {
            false
        }
    }

    private fun waitUntil(limit: Duration, message: String, condition: () -> Boolean) {
        val deadline: Instant = Instant.now().plus(limit)
        while (!condition()) {
            assertTrue(Instant.now().isBefore(deadline)) { "$message. ${log.path}" }
            Thread.sleep(50)
        }
    }

    private fun post(path: String, body: String = ""): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun uri(path: String): URI = URI("http://127.0.0.1:$port$path")

    // 줄마다 "|"로 나눈 값.
    private fun rows(sql: String): List<List<String>> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull().map { it.split("|") }

    private fun containers(): List<String> {
        val serverId: Path = ade.resolve("server-id")
        if (!serverId.exists()) return emptyList()
        return docker.run(root, "ps", "--all", "--quiet", "--filter", "label=ade.server=${serverId.readText()}").lines().filter { it.isNotBlank() }
    }

    private fun files(directory: String): List<String> =
        ade.resolve(directory).takeIf { it.exists() }?.listDirectoryEntries().orEmpty().map { it.name }

    private fun createImage() {
        val context: Path = Files.createDirectories(root.resolve("image"))
        val script = File(checkNotNull(javaClass.getResource("/fake-claude/claude")).toURI()).toPath()
        Files.copy(script, context.resolve("claude"))
        context.resolve("Dockerfile").writeText("FROM ade-agent\nCOPY --chmod=755 claude /usr/local/bin/claude\n")
        docker.run(context, "build", "--quiet", "--tag", name, ".")
    }

    private fun createOrigin() {
        origin.resolve("README.md").writeText("sample")
        listOf(
            listOf("init", "--quiet", "--initial-branch=develop"), listOf("add", "."),
            listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "first"),
        ).forEach { git.run(origin, *it.toTypedArray()) }
    }

    companion object {
        // 함께 실행하는 작업의 수.
        private const val WORKERS = 3
    }
}
