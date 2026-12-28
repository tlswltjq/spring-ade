package com.ade

import com.ade.storage.CommandLine
import com.ade.storage.FakeAnthropic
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
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer
import org.testcontainers.utility.MountableFile

// 별도의 process로 띄운 서버와 그것이 쓰는 것. 서버, git, container, MySQL은 진짜다.
// 가짜는 claude(ade-agent image에 가짜 script를 넣는다)와 GitHub API와 Anthropic API(테스트가 답한다), 대상 저장소(임시 폴더)다.
class RealServer(private val root: Path) : AutoCloseable {
    private val name: String = "ade-crash-${UUID.randomUUID()}"
    private val docker = CommandLine("docker", Duration.ofMinutes(5))
    private val ade: Path = Files.createDirectories(root.resolve("ade"))
    private val mysql: MySQLContainer = MySQLContainer("mysql:8.4").apply { start() }
    val jdbcClient: JdbcClient = JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, mysql.username, mysql.password))
    private val http: HttpClient = HttpClient.newHttpClient()
    private var port = 0

    val git = CommandLine("git", Duration.ofMinutes(1))
    val origin: Path = Files.createDirectories(root.resolve("remote/octo/sample.git"))
    val log: File = root.resolve("server.log").toFile()
    val gitHub = FakeGitHub()
    val anthropic = FakeAnthropic()
    val databasePort: Int = mysql.firstMappedPort

    var process: Process? = null
        private set
    var startedAt: Instant = Instant.EPOCH
        private set

    init {
        createImage()
        createOrigin()
    }

    // settings는 기본값을 대신한다.
    fun start(settings: Map<String, String> = emptyMap()) {
        port = ServerSocket(0).use { it.localPort }
        val all: Map<String, String> = mapOf(
            "server.port" to "$port",
            "spring.datasource.url" to mysql.jdbcUrl,
            "spring.datasource.username" to mysql.username,
            "spring.datasource.password" to mysql.password,
            "ade.worker.interval" to "50ms",
            "ade.worker.pull-request-interval" to "200ms",
            "ade.worker.concurrency" to "$WORKERS",
            // 같은 작업을 몇 번이든 끊는다.
            "ade.worker.max-interruptions" to "1000000",
            // 테스트하는 컴퓨터의 디스크와 상관없이 돌린다.
            "ade.worker.min-free-disk" to "0B",
            "ade.workspace.root" to "$ade",
            "ade.container.image" to name,
            "ade.container.gradle-volume" to name,
            "ade.default-agent" to "crash",
            "ade.resources[0].name" to "crash",
            "ade.resources[0].type" to "anthropic-api-key",
            // 작업 모두와 분석 하나.
            "ade.resources[0].concurrency" to "${WORKERS + 1}",
            // 끊긴 시도마다 예약한 금액이 빠진다.
            "ade.resources[0].budget-usd" to "1000000",
            "ade.resources[0].credential" to "crash-test-credential",
            "ade.anthropic.api-url" to anthropic.url,
            "ade.github.api-url" to gitHub.url,
            "ade.github.git-url" to root.resolve("remote").toUri().toString().trimEnd('/'),
            "ade.github.token" to FakeGitHub.TOKEN,
            "ade.repositories[0].name" to "octo/sample",
            "ade.repositories[0].base-branch" to "develop",
            "ade.repositories[0].checks[0].paths[0]" to ".",
            "ade.repositories[0].checks[0].run" to "sleep 0.5; test -s fake-claude.txt && test ! -e broken.txt",
        ) + settings
        startedAt = Instant.now()
        process = ProcessBuilder(
            listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-XX:TieredStopAtLevel=1", "-Xmx512m") +
                listOf("-cp", System.getProperty("ade.crash.server"), "com.ade.AdeApplicationKt") + all.map { (key, value) -> "--$key=$value" },
        ).directory(root.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).start()
    }

    fun kill(withChildren: Boolean) {
        val killed: Process = checkNotNull(process)
        val children: List<ProcessHandle> = if (withChildren) killed.descendants().toList() else emptyList()
        killed.destroyForcibly()
        children.forEach { it.destroyForcibly() }
        assertTrue(killed.waitFor(10, TimeUnit.SECONDS))
        process = null
    }

    fun waitUntilUp() = waitUntil(Duration.ofMinutes(1), "서버가 뜨지 않았다") {
        check(checkNotNull(process).isAlive) { "서버가 시작하다 멈췄다. ${log.path}" }
        try {
            http.send(HttpRequest.newBuilder(uri("/actuator/health")).build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200
        } catch (e: IOException) {
            false
        }
    }

    fun waitUntil(limit: Duration, message: String, condition: () -> Boolean) {
        val deadline: Instant = Instant.now().plus(limit)
        while (!condition()) {
            assertTrue(Instant.now().isBefore(deadline)) { "$message. ${log.path}" }
            Thread.sleep(50)
        }
    }

    fun registerAgent(name: String, body: String) {
        val request = HttpRequest.newBuilder(uri("/agents/$name")).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build()
        assertEquals(200, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    fun post(path: String, body: String = ""): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun uri(path: String): URI = URI("http://127.0.0.1:$port$path")

    // 서버를 켜 둔 채로 DB를 백업한다. 명령은 deploy/ade와 같다.
    fun backUp(): String = shell("exec mysqldump --user=${mysql.username} --password=${mysql.password} --single-transaction --no-tablespaces ${mysql.databaseName}")

    // 서버가 꺼져 있을 때 DB를 백업으로 되돌리고, 되살렸다고 적는다. deploy/ade와 같은 차례다.
    fun restore(backup: String) {
        val file: Path = Files.writeString(root.resolve("backup.sql"), "drop database ${mysql.databaseName}; create database ${mysql.databaseName}; use ${mysql.databaseName};\n$backup\ninsert into restoration (restored_at) values (utc_timestamp(6));\n")
        mysql.copyFileToContainer(MountableFile.forHostPath(file), "/tmp/backup.sql")
        shell("exec mysql --user=${mysql.username} --password=${mysql.password} ${mysql.databaseName} < /tmp/backup.sql")
    }

    private fun shell(command: String): String {
        val result = mysql.execInContainer("sh", "-c", command)
        assertEquals(0, result.exitCode) { result.stderr }
        return result.stdout
    }

    // 줄마다 "|"로 나눈 값.
    fun rows(sql: String): List<List<String>> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull().map { it.split("|") }

    // PR의 branch에 사람이 다른 파일을 고친 commit을 더하고, 그 commit을 돌려준다. 그사이 서버가 push했으면 git이 거절해 null이다.
    fun commitAsPerson(branch: String, file: String = "person.txt"): String? {
        val head: String = git.run(origin, "rev-parse", branch).trim()
        val blob: String = git.run(origin, "hash-object", "-w", "--stdin", input = "사람이 고쳤다").trim()
        val entries: String = git.run(origin, "ls-tree", head) + "100644 blob $blob\t$file\n"
        val tree: String = git.run(origin, "mktree", input = entries).trim()
        val commit: String = git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit-tree", tree, "-p", head, "-m", "사람의 commit").trim()
        return try {
            git.run(origin, "update-ref", "refs/heads/$branch", commit, head)
            commit
        } catch (e: IllegalStateException) {
            println("서버가 먼저 push했다: $branch")
            null
        }
    }

    // agent가 도는 container의 수.
    fun runningAgents(): Int = containers().count {
        try {
            "claude" in docker.run(root, "top", it)
        } catch (e: IllegalStateException) {
            // 목록을 읽은 뒤에 끝났거나 아직 뜨지 않았다.
            false
        }
    }

    fun containers(): List<String> {
        val serverId: Path = ade.resolve("server-id")
        if (!serverId.exists()) return emptyList()
        return docker.run(root, "ps", "--all", "--quiet", "--filter", "label=ade.server=${serverId.readText()}").lines().filter { it.isNotBlank() }
    }

    // 작업 공간의 폴더에 있는 파일.
    fun files(directory: String): List<String> =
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

    override fun close() {
        process?.destroyForcibly()?.waitFor()
        containers().forEach { docker.run(root, "rm", "--force", it) }
        docker.run(root, "volume", "rm", "--force", *listOf(name, "$name-2", "$name-3", "$name-check", "$name-check-2", "$name-check-3").flatMap { listOf("$it-caches", "$it-wrapper", "$it-downloads") }.toTypedArray())
        docker.run(root, "image", "rm", "--force", name)
        gitHub.close()
        anthropic.close()
        mysql.stop()
    }

    companion object {
        // 함께 실행하는 작업의 수.
        const val WORKERS = 3
    }
}
