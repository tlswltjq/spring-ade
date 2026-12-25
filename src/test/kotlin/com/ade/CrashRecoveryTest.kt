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
// 가짜는 claude(ade-agent image에 가짜 script를 넣는다)와 GitHub API와 Anthropic API(이 테스트가 답한다), 대상 저장소(임시 폴더)다.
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
    private val anthropic = FakeAnthropic()
    private val mysql: MySQLContainer = MySQLContainer("mysql:8.4").apply { start() }
    private val jdbcClient: JdbcClient = JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, mysql.username, mysql.password))
    private val http: HttpClient = HttpClient.newHttpClient()

    private var server: Process? = null
    private var port = 0
    private var startedAt: Instant = Instant.EPOCH
    // PR의 번호와 겹치지 않게 한다. 가짜 GitHub는 이슈와 PR의 댓글을 구분하지 않는다.
    private var issues = 10_000
    private val canceled: MutableSet<String> = mutableSetOf()
    // 사람이 commit을 더한 PR의 branch와 그 commit.
    private val personCommits: MutableMap<String, String> = mutableMapOf()
    // 댓글로 맡긴 이슈의 번호.
    private val commented: MutableSet<Int> = mutableSetOf()

    // 댓글로 시킨 PR의 번호.
    private val requested: MutableSet<Int> = mutableSetOf()

    @AfterEach
    fun cleanUp() {
        server?.destroyForcibly()?.waitFor()
        containers().forEach { docker.run(root, "rm", "--force", it) }
        docker.run(root, "volume", "rm", "--force", *listOf(name, "$name-2", "$name-3").flatMap { listOf("$it-caches", "$it-wrapper") }.toTypedArray())
        docker.run(root, "image", "rm", "--force", name)
        gitHub.close()
        anthropic.close()
        mysql.stop()
    }

    @Test
    @DisplayName("서버를 임의의 순간에 강제로 끝내고 다시 켜도, 작업마다 PR이 하나 열리고, CI 실패와 시킨 댓글마다 고친 commit이 하나만 더해지고, 답이 하나만 달리고, 남는 것이 없다")
    fun finishesEveryTaskOnce() {
        createImage()
        createOrigin()
        // PR을 늦게 만들거나, 만들고도 늦게 답하거나, 답하지 않고 끊는다.
        gitHub.beforeOpen = { if (Random.nextInt(4) == 0) Thread.sleep(Random.nextLong(3000)) }
        gitHub.afterOpen = {
            if (Random.nextInt(4) == 0) Thread.sleep(Random.nextLong(3000))
            Random.nextInt(5) != 0
        }

        // 댓글도 늦게 답하거나, 달고도 답하지 않고 끊는다.
        gitHub.afterComment = {
            if (Random.nextInt(4) == 0) Thread.sleep(Random.nextLong(2000))
            Random.nextInt(5) != 0
        }

        // agent가 한 번 고친 commit은 CI가 실패하고, 두 번 고친 commit은 통과한다. 가끔은 CI가 늦게 끝난다.
        gitHub.headOf = { git.run(origin, "rev-parse", it).trim() }
        gitHub.ciLog = "LoginTest 실패\n##[error]Process completed with exit code 1."
        gitHub.ciOf = { commit ->
            when {
                Random.nextInt(4) == 0 -> null
                git.run(origin, "show", "$commit:fake-claude.txt").trim().lines().size == 1 -> "failure"
                else -> "success"
            }
        }

        // 모델은 파일을 하나 읽고 제안 둘을 낸다. 늦게 답하기도 한다.
        anthropic.behavior = { request ->
            Thread.sleep(Random.nextLong(700))
            FakeAnthropic.message("tool_use", if (request["messages"].size() == 1) READ else SUBMIT)
        }

        val stages = sortedMapOf<String, Int>()
        val recoveries: MutableList<Long> = mutableListOf()
        // 지난번에 끊긴 작업과 그 상태.
        var cut: Cut? = null
        // schema는 죽이기 전에 만들어 둔다. MySQL은 하다 만 migration을 되돌리지 못해, 그때 죽으면 사람이 고쳐야 한다.
        start()
        waitUntilUp()
        registerAgent("crash", """{"model":"some-model","resources":["crash"]}""")
        registerAgent("analyst", """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["crash"],"budgetUsd":1}""")
        waitUntil(Duration.ofSeconds(10), "저장소를 보지 않았다") { rows("select repo from issue_watch").size == 1 }
        kill(withChildren = true)
        repeat(kills) { round ->
            start()
            // 가끔은 서버가 다 뜨기 전에 죽인다.
            if (Random.nextInt(10) == 0) {
                Thread.sleep(Random.nextLong(3000))
            } else {
                waitUntilUp()
                while (active("task") < 5) submit()
                while (active("analysis") < 2) submitAnalysis()
                submitByComment()
                val deadline: Instant = Instant.now().plusMillis(Random.nextLong(5000))
                while (Instant.now().isBefore(deadline)) {
                    if (cut?.let { isResumed(it) } == true) {
                        recoveries += Duration.between(startedAt, Instant.now()).toMillis()
                        cut = null
                    }
                    Thread.sleep(20)
                    if (Random.nextInt(100) == 0) commitAsPerson()
                    if (Random.nextInt(100) == 0) request()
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
        waitUntil(Duration.ofMinutes(5), "작업이나 분석이 모두 끝나지 않았거나 CI를 고치지 않은 PR이 있다") { active("task") + active("analysis") == 0 && unsettled() == 0 }
        report(stages, recoveries.sorted())
        verify()
        verifyAnalyses()
    }

    @Test
    @DisplayName("Ctrl+C나 SIGTERM으로 멈추거나 terminal을 닫으면 바로 agent를 지우고 끝난다. 실행하던 작업은 실패가 아니고, 다시 켜면 이어 간다")
    fun stopsAgentsAndResumes() {
        createImage()
        createOrigin()
        start()
        waitUntilUp()
        registerAgent("crash", """{"model":"some-model","resources":["crash"]}""")
        repeat(WORKERS) { submit("slow") }
        // terminal과 Gradle은 서버가 띄운 docker 명령에도 신호를 보낸다. kill은 서버에만 보낸다.
        val stops: List<Pair<String, Boolean>> = listOf("TERM" to true, "HUP" to true, "TERM" to false)
        for ((round: Int, stop: Pair<String, Boolean>) in stops.withIndex()) {
            waitUntil(Duration.ofMinutes(1), "agent가 뜨지 않았다") { runningAgents() == WORKERS }

            val process: Process = checkNotNull(server)
            val (signal: String, withChildren: Boolean) = stop
            val targets: List<ProcessHandle> = (if (withChildren) process.descendants().toList() else emptyList()) + process.toHandle()
            ProcessBuilder(listOf("kill", "-$signal") + targets.map { "${it.pid()}" }).start().waitFor()

            assertTrue(process.waitFor(20, TimeUnit.SECONDS)) { "서버가 끝나지 않았다. ${log.path}" }
            assertEquals(emptyList<String>(), containers())
            assertEquals(List(WORKERS) { listOf("RUNNING", "-", "${round + 1}") }, rows("select concat_ws('|', status, ifnull(failure_reason, '-'), (select count(*) from task_attempt a where a.task_id = t.id)) from task t"))
            start()
            waitUntilUp()
        }
        waitUntil(Duration.ofMinutes(1), "작업을 이어 가지 않았다") { rows("select id from task_attempt where status = 'RUNNING' and attempt_number = ${stops.size + 1}").size == WORKERS }
    }

    // agent가 도는 container의 수.
    private fun runningAgents(): Int = containers().count { "claude" in docker.run(root, "top", it) }

    private fun verify() {
        val tasks: List<List<String>> = rows("select concat_ws('|', id, status, ifnull(pr_url, '-'), ifnull(failure_reason, '-')) from task order by created_at")
        for (issue: Int in commented) {
            assertEquals(1, rows("select id from task where issue_number = $issue").size, "$issue")
            // 맡았다는 것과 어떻게 끝났는지.
            assertEquals(3, gitHub.comments.getValue(issue).size, "${gitHub.comments[issue]}")
        }
        println("댓글로 맡긴 이슈: ${commented.size}개")
        for ((id: String, status: String, prUrl: String, reason: String) in tasks) {
            val opened: List<Int> = gitHub.pullRequests.indices.filter { gitHub.pullRequests[it]["head"].asString() == "ade/task-$id" }
            val branch = "ade/task-$id"
            if (id in canceled) {
                // PR을 고치다가 취소했으면 PR은 남는다.
                assertEquals("CANCELED ${if (prUrl == "-") 0 else 1}", "$status ${opened.size}", id)
                continue
            }
            assertEquals("PR_OPENED - 1", "$status $reason ${opened.size}", id)
            assertEquals("${FakeGitHub.PR_URL}/${opened.single() + 1}", prUrl)
            // 끊긴 agent가 하다 만 파일이 섞이지 않았다. 처음 commit은 CI가 실패해 고치고, 댓글로 시키면 하나를 더한다.
            // CI가 실패한 것을 보기 전에 시켰으면 그것이 CI 실패까지 고친다.
            val isRequested: Boolean = opened.single() + 1 in requested
            val fixes: List<String> = rows("select concat_ws('|', kind) from task_fix where task_id = '$id' and result = 'PUSHED' order by fix_number").map { it.single() }
            assertTrue(fixes in (if (isRequested) listOf(listOf("REVIEW"), listOf("CI", "REVIEW")) else listOf(listOf("CI")))) { "$id $fixes" }
            val commits: Int = fixes.size + 1
            // 시킨 것마다 답이 하나 있다.
            assertEquals(if (isRequested) 2 else 0, gitHub.comments[opened.single() + 1].orEmpty().size, "$id ${gitHub.comments[opened.single() + 1]}")
            assertEquals(List(commits) { "fake-claude가 고쳤다" }, git.run(origin, "show", "$branch:fake-claude.txt").trim().lines(), id)
            assertEquals("$commits", git.run(origin, "rev-list", "--count", "--author=ade@localhost", "develop..$branch").trim(), id)
            // 사람의 commit은 그대로 있다.
            val person: String? = personCommits[branch]
            if (person != null) git.run(origin, "merge-base", "--is-ancestor", person, branch)
            assertEquals("${if (person == null) commits else commits + 1}", git.run(origin, "rev-list", "--count", "develop..$branch").trim(), id)
        }
        // agent가 끝난 작업에 agent를 다시 실행하지 않았다.
        assertEquals(emptyList<List<String>>(), rows("select task_id from task_attempt where status = 'SUCCEEDED' group by task_id, fix_number having count(*) > 1"))
        // agent가 끝난 뒤에 취소한 작업의 것만 남는다. 다시 맡기면 쓴다.
        val usable: Set<String> = rows("select t.id from task t join task_attempt a on a.task_id = t.id where t.status = 'CANCELED' and a.status = 'SUCCEEDED' and a.fix_number = t.fix_number")
            .map { it.single() }.toSet()
        // 서버는 끝난 상태를 저장한 뒤에 지운다.
        waitUntil(Duration.ofSeconds(10), "container나 작업 공간이 남았다") {
            containers().isEmpty() && (files("tasks") + files("git")).toSet() == usable && files("partial").isEmpty()
        }
    }

    // 끊긴 분석은 INTERRUPTED로 끝나고, 제안은 성공한 분석에만 한 번 저장된다.
    private fun verifyAnalyses() {
        val analyses: List<List<String>> = rows(
            "select concat_ws('|', a.status, (select count(*) from analysis_proposal p where p.analysis_id = a.id), " +
                "case when a.charged_usd is null then '모름' when a.charged_usd = a.reserved_usd then '전부' else '쓴 만큼' end) from analysis a",
        )
        println("분석 ${analyses.size}개: ${analyses.groupingBy { it.first() }.eachCount()}")
        assertEquals(emptySet<List<String>>(), analyses.toSet() - setOf(listOf("SUCCEEDED", "2", "쓴 만큼"), listOf("INTERRUPTED", "0", "전부")))
        // 마지막에는 끝까지 실행했다.
        assertTrue(analyses.any { it.first() == "SUCCEEDED" })
    }

    private fun report(stages: Map<String, Int>, recoveries: List<Long>) {
        println("강제 종료 ${kills}번, 작업 ${rows("select id from task").size}개(취소 ${canceled.size}개), PR ${gitHub.pullRequests.size}개, agent 실행 ${rows("select id from task_attempt").size}번, 사람의 commit ${personCommits.size}개")
        println("PR을 고친 결과: ${rows("select concat(kind, ' ', ifnull(result, '취소')) from task_fix").groupingBy { it.single() }.eachCount()}, 댓글로 시킨 PR ${requested.size}개")
        stages.forEach { (stage, count) -> println("  $stage: ${count}번") }
        println(
            "서버를 켜고 끊긴 작업을 다시 시작하기까지(${recoveries.size}번): " +
                "중앙값 ${recoveries.getOrNull(recoveries.size / 2)}ms, 최대 ${recoveries.lastOrNull()}ms",
        )
    }

    private class Cut(val id: String, val stage: String)

    // 서버가 죽을 때 하던 작업 가운데 가장 오래된 것.
    private fun findCut(): Cut? = rows(
        "select concat_ws('|', t.id, t.status, t.cancel_state, if(t.fix_number = 0, '-', 'PR을 고치다가 '), ifnull((select a.status from task_attempt a where a.task_id = t.id " +
            "order by a.attempt_number desc limit 1), '-')) from task t where t.status in ('RUNNING', 'PUSHED') order by t.status desc, t.created_at",
    ).firstOrNull()?.let { (id, status, cancel, fixing, attempt) ->
        val stage: String = when {
            cancel == "REQUESTED" -> "취소하는 중"
            status == "PUSHED" -> "PR을 여는 중"
            cancel == "CLOSED" -> "push하는 중"
            attempt == "SUCCEEDED" -> "검증하는 중"
            else -> "agent를 준비하거나 실행하는 중"
        }
        Cut(id, fixing.removePrefix("-") + stage)
    }

    // 다시 켠 서버가 그 작업을 꺼냈거나 끝냈다.
    private fun isResumed(cut: Cut): Boolean = jdbcClient
        .sql("select count(*) from task where id = ? and updated_at > ? and status not in ('QUEUED', 'PUSHED')")
        .params(cut.id, LocalDateTime.ofInstant(startedAt, ZoneOffset.UTC)).query(Int::class.java).single() == 1

    private fun active(table: String): Int = rows("select id from $table where active = 1").size

    // PR마다 한 번, 사람이 댓글로 시킨다. 취소한 작업에는 시키지 않는다. 시키면 다시 시작한다.
    private fun request() {
        val index: Int = gitHub.pullRequests.indices.filter { it + 1 !in requested && gitHub.pullRequests[it]["head"].asString().removePrefix("ade/task-") !in canceled }.randomOrNull() ?: return
        requested += index + 1
        gitHub.comment(index + 1, "/ade 한 줄 더 고친다")
    }

    // 이슈에 댓글로 맡긴다.
    private fun submitByComment() {
        val issue: Int = ++issues
        gitHub.issues[issue] = "할 일\n\nfake-claude: works"
        gitHub.comment(issue, "/ade")
        commented += issue
    }

    // 아직 할 일이 남은 PR과 접수하지 않은 댓글, 달지 않은 댓글의 수. CI 결과를 모르거나, 실패했거나, 시킨 것을 아직 하지 않았다. 고치다가 취소한 것은 뺀다.
    private fun unsettled(): Int = requested.count { !isAnswered(it) } + (commented.size - rows("select comment_url from issue_request").size) + rows("select id from reply where sent_at is null").size + rows("select task_id from pull_request p join task t on t.id = p.task_id where t.status <> 'CANCELED' and ifnull(p.ci_status, '-') <> 'PASSED'").size

    private fun isAnswered(number: Int): Boolean =
        gitHub.pullRequests[number - 1]["head"].asString().removePrefix("ade/task-") in canceled || gitHub.comments[number].orEmpty().size > 1

    // PR마다 한 번, 사람이 다른 파일을 고친 commit을 더한다. 그사이 서버가 push했으면 git이 거절한다.
    private fun commitAsPerson() {
        val branch: String = gitHub.pullRequests.map { it["head"].asString() }.filter { it !in personCommits }.randomOrNull() ?: return
        val head: String = git.run(origin, "rev-parse", branch).trim()
        val blob: String = git.run(origin, "hash-object", "-w", "--stdin", input = "사람이 고쳤다").trim()
        val entries: String = git.run(origin, "ls-tree", head) + "100644 blob $blob\tperson.txt\n"
        val tree: String = git.run(origin, "mktree", input = entries).trim()
        val commit: String = git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit-tree", tree, "-p", head, "-m", "사람의 commit").trim()
        try {
            git.run(origin, "update-ref", "refs/heads/$branch", commit, head)
            personCommits[branch] = commit
        } catch (e: IllegalStateException) {
            println("서버가 먼저 push했다: $branch")
        }
    }

    private fun submitAnalysis() {
        val issue: Int = ++issues
        gitHub.issues[issue] = "나눌 일"
        assertEquals(201, post("/analyses", """{"repo":"octo/sample","issue":$issue,"agent":"analyst"}""").statusCode())
    }

    private fun submit(scenario: String = "works") {
        val issue: Int = ++issues
        gitHub.issues[issue] = "할 일\n\nfake-claude: $scenario"
        assertEquals(201, post("/tasks", """{"repo":"octo/sample","issue":$issue}""").statusCode())
    }

    private fun registerAgent(name: String, body: String) {
        val request = HttpRequest.newBuilder(uri("/agents/$name")).header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)).build()
        assertEquals(200, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    private fun cancelRunning() {
        // 댓글로 시킨 작업은 취소해도 그 댓글을 보고 다시 시작할 수 있다.
        val isRequested: (String) -> Boolean = { id -> requested.any { gitHub.pullRequests[it - 1]["head"].asString() == "ade/task-$id" } }
        val id: String = rows("select id from task where status = 'RUNNING'").map { it.single() }.firstOrNull { !isRequested(it) } ?: return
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
            "ade.worker.pull-request-interval" to "200ms",
            "ade.worker.concurrency" to "$WORKERS",
            // 이 테스트는 같은 작업을 몇 번이든 끊는다.
            "ade.worker.max-interruptions" to "1000000",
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

        private val READ: Map<String, Any> = FakeAnthropic.toolUse("t1", "read_file", mapOf("path" to "README.md"))
        private val SUBMIT: Map<String, Any> = FakeAnthropic.toolUse(
            "t2", "submit_plan",
            mapOf(
                "summary" to "나눈다",
                "questions" to emptyList<Any>(),
                "proposals" to listOf("a", "b").map { mapOf("scope" to it, "instruction" to "고친다", "reason" to "작다", "evidence_files" to listOf("README.md")) },
            ),
        )
    }
}
