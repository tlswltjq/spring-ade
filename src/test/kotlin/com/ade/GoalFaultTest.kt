package com.ade

import com.ade.api.ui.Page
import com.ade.api.ui.PageForm
import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHubApp
import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 저장소마다 지시(Goal)를 하나씩 맡기고, 서버 밖의 장애와 강제 종료를 겹쳐도 이슈, PR, 병합, 질문이 하나씩만 생기고 끝까지 가는지 본다.
// 서버는 진짜 process고(RealServer), GitHub는 비공개 저장소와 App을 흉내 내는 FakeGitHubApp이다.
@Tag("fault")
class GoalFaultTest(
    @param:TempDir(cleanup = CleanupMode.ON_SUCCESS) private val root: Path,
) {
    private val seconds: Long = System.getProperty("ade.fault.seconds").toLong()
    private val random = Random(System.getProperty("ade.fault.seed").toLong())
    private val real = RealServer(root)
    private val gitHub = FakeGitHubApp(Files.createDirectories(root.resolve("github")))
    private val database = FaultyPort(real.databasePort)

    // API와 git이 모두 이것을 지난다. 로그인은 바로 간다.
    private val gitHubPort = FaultyPort(URI(gitHub.url).port)
    private val git = CommandLine("git", Duration.ofMinutes(1))
    private val json: JsonMapper = JsonMapper.builder().build()
    private val port: Int = ServerSocket(0).use { it.localPort }
    private val key: Path = gitHub.writePrivateKey(root.resolve("key.pem"))
    private val faults: MutableMap<String, Int> = sortedMapOf()
    private val lost: MutableMap<String, AtomicInteger> = ConcurrentHashMap()
    private var browser: HttpClient = newBrowser()

    // 저장소 하나에 Goal 하나다.
    private class Work(val repository: FakeGitHubApp.Repository, val project: String, val asks: Boolean) {
        @Volatile
        var goal: String? = null
    }

    @AfterEach
    fun cleanUp() {
        println("server.log: ${real.log}")
        database.close()
        gitHubPort.close()
        real.close()
        gitHub.close()
    }

    @Test
    @DisplayName("DB와 GitHub가 끊기고 서버가 멈추기를 되풀이해도, 지시마다 이슈와 PR과 병합과 질문이 하나씩만 생기고 끝난다")
    fun settles() {
        val installation: Long = gitHub.install("octo", accountId = OPERATOR)
        val repositories: List<FakeGitHubApp.Repository> = (1..GOALS).map { number ->
            gitHub.addRepository(installation, "octo/r$number", mapOf("build.gradle.kts" to "", "gradlew" to "#!/bin/sh\ntest \"$1\" = test && test -f README.md\n")).also(gitHub::mergeInGit)
        }
        gitHub.addUser("octo", OPERATOR, admin = repositories.map { it.id }.toSet())
        start()
        waitUntilUp()
        open(LOGIN)
        val works: List<Work> = repositories.mapIndexed { index, repository ->
            val home: String = press(open("/ui/projects/import"), "import-${repository.id}").response.uri().path.removeSuffix("/settings")
            press(open("$home/settings"), "save")
            Work(repository, home.substringAfterLast('/'), asks = index % 2 == 1)
        }
        works.forEach { work -> real.waitUntil(Duration.ofMinutes(2), "시작하지 못했다: ${work.project}") { real.rows("select state from project where id = '${work.project}'").single().single() == "READY" } }
        println("저장소 ${works.size}개를 등록했다")

        works.forEach { loseMergeAnswers(it.repository) }
        val deadline: Instant = Instant.now().plusSeconds(seconds)
        val injector: Thread = Thread.ofPlatform().start {
            while (Instant.now().isBefore(deadline)) {
                Thread.sleep(random.nextLong(2500))
                inject()
            }
            heal()
        }
        works.forEach { work ->
            beginGoal(work)
            answerQuestions()
            val next: Instant = Instant.now().plusMillis(seconds * 700 / works.size)
            while (Instant.now().isBefore(next)) {
                answerQuestions()
                forgetLag()
                Thread.sleep(300)
            }
        }
        injector.join()
        println("일으킨 장애: $faults, 잃은 답: $lost")
        try {
            real.waitUntil(Duration.ofMinutes(5), "끝나지 않았다") {
                answerQuestions()
                forgetLag()
                unsettled(works).isEmpty()
            }
        } finally {
            report(works)
        }
        // 끝난 뒤에 더 하는 것이 없는지도 본다.
        Thread.sleep(5000)
        verify(works)
    }

    private fun start() = real.start(
        mapOf(
            "server.port" to "$port",
            "spring.datasource.url" to "jdbc:mysql://127.0.0.1:${database.port}/test",
            "ade.mode" to "app",
            "ade.github.api-url" to "http://127.0.0.1:${gitHubPort.port}",
            "ade.github.git-url" to "http://127.0.0.1:${gitHubPort.port}",
            "ade.app.web-url" to gitHub.url,
            "ade.app.base-url" to "http://127.0.0.1:$port",
            "ade.app.id" to "${gitHub.appId}",
            "ade.app.slug" to gitHub.slug,
            "ade.app.client-id" to gitHub.clientId,
            "ade.app.client-secret" to gitHub.clientSecret,
            "ade.app.private-key-path" to "$key",
            "ade.app.operator-id" to "$OPERATOR",
            // 얼마를 썼는지 모르는 시도는 상한만큼 쓴 것으로 센다. 강제 종료를 되풀이하면 그것만으로 상한에 닿는다.
            "ade.worker.task-budget-usd" to "100000",
            "ade.goal.budget-usd" to "100000",
        ),
    )

    private fun waitUntilUp() = real.waitUntil(Duration.ofMinutes(1), "서버가 뜨지 않았다") {
        check(checkNotNull(real.process).isAlive) { "서버가 시작하다 멈췄다. ${real.log.path}" }
        try {
            HttpClient.newHttpClient().use { it.send(request("/actuator/health").build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200 }
        } catch (e: IOException) {
            false
        }
    }

    // ---- 장애

    private fun inject() {
        val fault: String = FAULTS.random(random)
        faults.merge(fault, 1, Int::plus)
        val lasts: Long = 100 + random.nextLong(4000)
        when (fault) {
            "DB 끊김" -> database.mode = FaultyPort.Mode.REFUSE
            "DB 순간 끊김" -> database.cut()
            "DB 답 잃음" -> database.mode = FaultyPort.Mode.LOSE_ANSWER
            "DB 멈춤" -> database.mode = FaultyPort.Mode.STALL
            "GitHub 끊김" -> gitHubPort.mode = FaultyPort.Mode.REFUSE
            "GitHub 답 모두 잃음" -> gitHubPort.mode = FaultyPort.Mode.LOSE_ANSWER
            "GitHub 멈춤" -> gitHubPort.mode = FaultyPort.Mode.STALL
            "GitHub 502" -> gitHub.intercept = { answer(it, 502) }
            "GitHub 가끔 502" -> gitHub.intercept = { if (Random.nextInt(3) == 0) answer(it, 502) else true }
            // git에는 API의 한도가 없다. 너무 잦으면 429로 답한다. git의 403은 권한이 없다는 뜻이다.
            "GitHub 한도" -> gitHub.intercept = {
                it.responseHeaders.add("Retry-After", "1")
                answer(it, if (isGit(it)) 429 else 403)
            }
            "GitHub 느림" -> gitHub.intercept = { Thread.sleep(Random.nextLong(2000)); true }
            "GitHub 이상한 답" -> gitHub.intercept = { if (isGit(it)) answer(it, 502) else answer(it, 200, "<html>unicorn</html>") }
            "쓴 답 잃음" -> losing = true
            "서버 강제 종료" -> {
                // 쓴 답을 잃는 것과 겹치면 더 자주 어긋난다.
                real.kill(withChildren = random.nextBoolean())
                start()
                waitUntilUp()
                return
            }
        }
        Thread.sleep(if (fault == "쓴 답 잃음") lasts * 2 else lasts)
        heal()
    }

    private fun isGit(exchange: HttpExchange): Boolean = ".git/" in exchange.requestURI.path

    @Volatile
    private var losing = false

    private fun lose(what: String): Boolean {
        if (!losing) return true
        lost.computeIfAbsent(what) { AtomicInteger() }.incrementAndGet()
        return false
    }

    private fun loseMergeAnswers(repository: FakeGitHubApp.Repository) = with(repository) {
        afterCreateIssue = { lose("이슈 만들기") }
        afterOpen = { lose("PR 열기") }
        afterComment = { lose("댓글") }
        val merge: (String, String) -> String = onMerge
        onMerge = { branch, title ->
            merge(branch, title).also {
                // 병합의 답에는 고리가 없다. 답이 나가는 동안 연결을 끊는다.
                if (!lose("병합")) {
                    gitHubPort.mode = FaultyPort.Mode.LOSE_ANSWER
                    Thread.ofVirtual().start {
                        Thread.sleep(300)
                        if (gitHubPort.mode == FaultyPort.Mode.LOSE_ANSWER) gitHubPort.mode = FaultyPort.Mode.PASS
                    }
                }
            }
        }
    }

    private fun heal() {
        database.mode = FaultyPort.Mode.PASS
        gitHubPort.mode = FaultyPort.Mode.PASS
        gitHub.intercept = { true }
        losing = false
    }

    private fun answer(exchange: HttpExchange, status: Int, body: String = """{"message":"error"}"""): Boolean {
        exchange.responseHeaders.add("Content-Type", if (body.startsWith("<")) "text/html" else "application/json")
        exchange.sendResponseHeaders(status, body.length.toLong())
        exchange.responseBody.use { it.write(body.toByteArray()) }
        return false
    }

    // ---- 사람

    // 답을 받을 때까지 같은 key로 다시 누른다. browser가 하는 것과 같다.
    private fun beginGoal(work: Work) {
        val scenario: String = if (work.asks) "goal-asks" else "goal"
        val body = """{"instruction":"두 줄을 더한다\nfake-claude: $scenario"}"""
        val answer: JsonNode = untilAnswered("/api/v1/projects/${work.project}/goals", body, setOf(200, 201), "one")
        work.goal = answer["id"].asString()
    }

    private fun answerQuestions() = real.rows("select id from inquiry where status = 'OPEN' and subject_kind = 'GOAL' and question = '$QUESTION'").forEach { (id) ->
        untilAnswered("/inquiries/$id/answer", """{"option":1}""", setOf(200))
    }

    private fun untilAnswered(path: String, body: String, wanted: Set<Int>, idempotencyKey: String? = null): JsonNode {
        val limit: Instant = Instant.now().plus(Duration.ofMinutes(2))
        while (true) {
            try {
                val csrf: JsonNode = json.readTree(browser.send(request("/api/v1/session").build(), HttpResponse.BodyHandlers.ofString()).body())["csrf"]
                val request: HttpRequest.Builder = request(path).header("Content-Type", "application/json").header(csrf["headerName"].asString(), csrf["token"].asString()).POST(HttpRequest.BodyPublishers.ofString(body))
                if (idempotencyKey != null) request.header("Idempotency-Key", idempotencyKey)
                val response: HttpResponse<String> = browser.send(request.build(), HttpResponse.BodyHandlers.ofString())
                if (response.statusCode() in wanted) return json.readTree(response.body())
                if (response.statusCode() !in setOf(401, 403, 500, 502, 503)) println("$path ${response.statusCode()} ${response.body().take(300)}")
            } catch (e: Exception) {
                // 서버가 꺼졌거나 로그인하지 못했다.
            }
            assertTrue(Instant.now().isBefore(limit)) { "답을 받지 못했다: $path" }
            Thread.sleep(300)
            browser = newBrowser()
            try {
                browser.send(request(LOGIN).build(), HttpResponse.BodyHandlers.discarding())
            } catch (e: IOException) {
                // 다음에 다시 한다.
            }
        }
    }

    // 만들어졌는지 모르는 이슈는 GitHub의 목록에 나올 때까지 2분을 기다린다. 여기의 장애는 길어야 몇 초라, 15초가 지난 것은 2분이 지난 것으로 한다.
    private fun forgetLag() = listOf("goal", "goal_issue").forEach { table ->
        real.jdbcClient.sql("update $table set issue_requested_at = issue_requested_at - interval 3 minute where issue_number is null and issue_requested_at between utc_timestamp(6) - interval 2 minute and utc_timestamp(6) - interval 15 second").update()
    }

    // ---- 확인

    private fun unsettled(works: List<Work>): List<String> = works.flatMap { work ->
        val (status, closed) = real.rows("select concat(status, '|', issue_closed_at is not null) from goal where id = '${work.goal}'").single()
        listOfNotNull("${work.repository.name} $status".takeIf { status != "DONE" }, "${work.repository.name} 이슈를 닫지 않음".takeIf { status == "DONE" && (closed != "1" || work.repository.closedIssues != work.repository.createdIssues) })
    } + real.rows("select id from reply where sent_at is null").map { "답 ${it.single()}" } + real.rows("select id from task where active = 1").map { "작업 ${it.single()}" }

    private fun report(works: List<Work>) {
        unsettled(works).forEach { println("  남음 $it") }
        works.forEach { work ->
            println("${work.repository.name} ${work.goal}: 만든 이슈 ${work.repository.createdIssues.sorted()} 닫은 것 ${work.repository.closedIssues.sorted()} PR ${work.repository.pullRequests.size} 병합 ${work.repository.merges.size}")
            print("goal", "select concat_ws(' ', status, 'round', round, 'issue', issue_number, issue_requested_at, 'refusals', issue_refusals, left(note, 120)) from goal where id = '${work.goal}'")
            print("round", "select concat_ws(' ', r.round, r.outcome, 'retries', r.retries, t.status, left(t.failure_reason, 120)) from goal_round r join task t on t.id = r.task_id where r.goal_id = '${work.goal}' order by round")
            print("issue", "select concat_ws(' ', i.number, i.round, i.issue_number, i.status, 'retries', i.retries, t.id, t.status, left(t.failure_reason, 120), left(i.reason, 120)) from goal_issue i left join task t on t.id = i.task_id where i.goal_id = '${work.goal}' order by number")
            print("merge", "select concat_ws(' ', a.task_id, a.status, left(a.reason, 120)) from auto_merge a join task t on t.id = a.task_id where t.goal_id = '${work.goal}'")
        }
        print("질문", "select concat_ws(' ', id, subject_kind, subject_id, status, left(question, 200)) from inquiry")
        print("시도", "select concat_ws(' ', count(*), what) from (select concat_ws(' ', status, left(failure_reason, 100)) as what from task_attempt) a group by what")
        print("고치기", "select concat_ws(' ', count(*), what) from (select concat_ws(' ', kind, result) as what from task_fix) f group by what")
    }

    private fun print(name: String, sql: String) = real.jdbcClient.sql(sql).query(String::class.java).list().forEach { println("  $name $it") }

    private fun verify(works: List<Work>) {
        assertEquals(works.size, real.rows("select id from goal").size, "같은 key로 여러 번 눌러도 Goal은 하나다")
        works.forEach { work ->
            val repository: FakeGitHubApp.Repository = work.repository
            val recorded: List<Int> = real.rows("select issue_number from goal where id = '${work.goal}' union all select issue_number from goal_issue where goal_id = '${work.goal}'").map { it.single().toInt() }
            assertEquals(repository.createdIssues.sorted(), recorded.sorted()) { "${repository.name}: GitHub의 이슈와 기록이 다르다" }
            assertEquals(3, recorded.distinct().size) { "${repository.name}: 이슈 ${repository.titles}" }
            assertEquals(repository.pullRequests.size, repository.pullRequests.map { it["head"].asString() }.distinct().size)
            assertEquals(2, repository.pullRequests.size) { "${repository.name}: PR" }
            assertEquals(listOf("1", "2"), repository.merges.map { it.substringBefore(' ') }.sorted()) { "${repository.name}: 병합" }
            assertEquals(2, git.run(gitHub.folderOf(repository.name), "show", "main:fake-claude.txt").trim().lines().size) { "${repository.name}: 병합한 내용" }
            assertEquals(if (work.asks) listOf("QUESTION", "ISSUES", "DONE") else listOf("ISSUES", "DONE"), real.rows("select outcome from goal_round where goal_id = '${work.goal}' order by round").map { it.single() }) { repository.name }
            assertEquals(if (work.asks) listOf(QUESTION) else emptyList(), real.rows("select question from inquiry where subject_id = '${work.goal}'").map { it.single() }) { "${repository.name}: 질문" }
            val posted: List<String> = repository.comments.values.flatten().filter { it.startsWith("<!-- ade:") }.map { it.lines().first() }
            assertEquals(real.rows("select r.id from reply r where r.project_id = '${work.project}'").map { "<!-- ade:${it.single()} -->" }.sorted(), posted.sorted()) { "${repository.name}: 댓글" }
        }
        // 장애 때문에 실패한 작업은 없다. 나눈 것은 한 번씩만 실행했다.
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', id, kind, failure_reason) from task where status in ('FAILED', 'CANCELED')"))
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', task_id, fix_number) from task_attempt where status = 'SUCCEEDED' group by task_id, fix_number having count(*) > 1"))
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', goal_id, round, retries) from goal_round where retries > 0"))
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', goal_id, number, retries) from goal_issue where retries > 0 or issue_refusals > 0"))
        real.waitUntil(Duration.ofSeconds(15), "container가 남았다") { real.containers().isEmpty() }
    }

    // ---- HTTP

    private fun open(path: String): Page = send(request(path))

    private fun press(page: Page, button: String): Page = send(PageForm(page, button).request(port))

    private fun send(request: HttpRequest.Builder): Page = Page(browser.send(request.build(), HttpResponse.BodyHandlers.ofString())).also {
        assertEquals(200, it.response.statusCode()) { "${it.response.uri().path}\n${it.text}" }
    }

    private fun request(path: String): HttpRequest.Builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(20))

    private fun newBrowser(): HttpClient = HttpClient.newBuilder().cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ALL)).followRedirects(HttpClient.Redirect.NORMAL).build()

    companion object {
        private const val OPERATOR = 7L
        private const val GOALS = 6
        private const val LOGIN = "/oauth2/authorization/github"
        private const val QUESTION = "파일의 이름을 무엇으로 할까"
        private val FAULTS: List<String> = listOf(
            "DB 끊김", "DB 순간 끊김", "DB 답 잃음", "DB 멈춤", "GitHub 끊김", "GitHub 답 모두 잃음", "GitHub 멈춤", "GitHub 502", "GitHub 가끔 502", "GitHub 한도", "GitHub 느림", "GitHub 이상한 답",
            "쓴 답 잃음", "쓴 답 잃음", "쓴 답 잃음", "서버 강제 종료", "서버 강제 종료",
        )
    }
}
