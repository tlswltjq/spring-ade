package com.ade

import com.ade.api.ui.Page
import com.ade.api.ui.PageForm
import com.ade.domain.GoalObstacle
import com.ade.storage.CommandLine
import com.ade.storage.FakeGitHubApp
import com.ade.storage.isDeadlock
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
import org.springframework.dao.CannotAcquireLockException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 지시(Goal)를 맡기거나 밖에서 PR을 열고, 서버 밖의 장애와 강제 종료를 겹쳐도 이슈, PR, 병합, 질문이 하나씩만 생기고 끝까지 가는지 본다.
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
    private val injected: MutableMap<String, Int> = sortedMapOf()
    private val lost: MutableMap<String, AtomicInteger> = ConcurrentHashMap()
    private var browser: HttpClient = newBrowser()

    // PR에서 답한 질문.
    private val answered: MutableSet<String> = mutableSetOf()

    // Goal 하나의 상한. 얼마를 썼는지 모르는 시도는 상한만큼 쓴 것으로 세므로, 강제 종료를 되풀이하면 그것만으로 닿는다. 상한을 보는 테스트가 아니면 닿지 않게 둔다.
    private var budget = 100_000

    // Goal 하나. scenario는 가짜 claude가 할 일이다.
    private class Work(val repository: FakeGitHubApp.Repository, val project: String, val scenario: String) {
        @Volatile
        var goal: String? = null
    }

    // 밖에서 연 PR을 올린 사람이 하는 일. 파일마다 하나씩 고쳐 서로 충돌하지 않는다.
    private enum class Outside(val file: String, val content: String) {
        // 묻지 않고 병합한다.
        SMALL("small.txt", RIGHT),

        // 정해 둔 줄 수를 넘어 깊은 리뷰까지 한다.
        LARGE("large.txt", RIGHT.repeat(400)),

        // 사람이 볼 파일이라 묻는다. 병합한다고 화면이나 PR에서 답한다.
        ASKED("asked.sh", RIGHT),
        ASKED_ON_PULL_REQUEST("commented.sh", RIGHT),

        // 병합하지 않는다고 답한다.
        DECLINED("declined.sh", RIGHT),

        // 열자마자 틀린 commit을 더하고, 돌아오면 고친다.
        WAVERING("wavering.txt", RIGHT),

        // 리뷰를 통과한 뒤 병합하기 전에 그렇게 한다. 늦어서 먼저 병합됐으면 그대로 둔다.
        WAVERING_AFTER_REVIEW("reviewed.txt", RIGHT),
        ;

        val branch: String = "feature/$name"
        val isAsked: Boolean get() = file.endsWith(".sh")
        val isWavering: Boolean get() = this == WAVERING || this == WAVERING_AFTER_REVIEW
    }

    private inner class OutsidePullRequest(val repository: FakeGitHubApp.Repository, val project: String, val kind: Outside) {
        // 올린 사람의 작업 폴더. PR마다 따로 둔다.
        private val folder: Path = Files.createTempDirectory(root, "person")
        val number: Int

        // 틀린 commit을 더했으면 그 commit.
        var wrong: String? = null
            private set
        private var isFixed = false

        init {
            git.run(folder, "clone", "--quiet", "${gitHub.folderOf(repository.name)}", ".")
            git.run(folder, "checkout", "--quiet", "-b", kind.branch)
            push(kind.content)
            number = gitHub.openPullRequest(repository, kind.branch, title = kind.name)
        }

        val isMerged: Boolean get() = "merged_at" in repository.changes[number].orEmpty()

        // 병합할 수 있는 마지막 내용.
        val last: String get() = if (wrong == null) kind.content else kind.content + RIGHT

        fun attend() {
            if (!kind.isWavering || isMerged || isFixed) return
            val seen: String? = wrong
            when {
                seen != null -> if (has("auto_merge a", "a.status = 'RETURNED' and a.head_commit = '$seen'")) isFixed = push(last) != null
                kind == Outside.WAVERING || has("task_fix a", "a.result = 'APPROVED'") -> wrong = push(kind.content + WRONG)
            }
        }

        // 서버가 이 PR을 두고 적은 것이 있는지.
        private fun has(table: String, condition: String): Boolean =
            real.rows("select t.id from $table join task t on t.id = a.task_id where t.project_id = '$project' and t.issue_number = $number and $condition").isNotEmpty()

        // 병합과 겹치지 않는다. 이미 병합했으면 더하지 않는다. 서버가 기준 branch를 합쳤으면 그 위에 더한다.
        private fun push(content: String): String? = synchronized(repository) {
            if (repository.pullRequests.any { it["head"].asString() == kind.branch }) {
                if (isMerged) return null
                git.run(folder, "pull", "--quiet", "--ff-only", "origin", kind.branch)
            }
            Files.writeString(folder.resolve(kind.file), content)
            git.run(folder, "add", "--all")
            git.run(folder, "-c", "user.name=octo", "-c", "user.email=octo@example.com", "commit", "--quiet", "--message=${kind.name}")
            git.run(folder, "push", "--quiet", "origin", kind.branch)
            git.run(folder, "rev-parse", "HEAD").trim()
        }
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
        val works: List<Work> = register(6).mapIndexed { index, (repository, project) -> Work(repository, project, if (index % 2 == 1) ASKS else "goal") }
        run(works)
    }

    @Test
    @DisplayName("한 프로젝트에 맡긴 지시 여럿이 같은 파일을 고쳐 충돌해도, 서로의 이슈와 PR을 건드리지 않고 저마다 끝난다")
    fun settlesTogether() {
        val works: List<Work> = register(2).flatMap { (repository, project) -> listOf("a", "b", "c").map { Work(repository, project, "goal-of-$it") } }
        run(works)
    }

    @Test
    @DisplayName("얼마를 썼는지 모르는 시도가 쌓여도 지시의 금액 상한을 넘지 않는다. 닿으면 답할 때까지 새로 실행하지 않고, 답하면 이어서 끝낸다")
    fun keepsBudget() {
        // 도중에 끊긴 시도 하나면 닿는다.
        budget = 6
        val works: List<Work> = register(4).map { (repository, project) -> Work(repository, project, "goal") }
        run(works, FAULTS + List(FAULTS.size) { KILL_RUNNING })
        assertTrue(works.sumOf { countRaises(it) } > 0, "상한에 한 번도 닿지 않았다")
    }

    @Test
    @DisplayName("밖에서 연 PR은 장애가 겹쳐도 리뷰한 코드만 한 번씩 병합하고, 최종 결정권자에게 물은 것은 답한 대로 한다")
    fun mergesOutside() {
        val projects: List<Pair<FakeGitHubApp.Repository, String>> = register(2)
        val opened: MutableList<OutsidePullRequest> = mutableListOf()
        val steps: List<() -> Unit> = Outside.entries.shuffled(random).flatMap { kind -> projects.map { (repository, project) -> { opened += OutsidePullRequest(repository, project, kind) } } }
        fun attendAll() {
            opened.forEach { it.attend() }
            decide(opened)
        }
        // 병합을 시키고 답을 잃으면 5분 동안 다시 시키지 않는다(MergeSender.isSent). 그동안 같은 저장소의 다른 PR도 기다린다.
        disturb(projects.map { it.first }, FAULTS, steps, ::attendAll, { unsettledOutside(opened) }, { reportOutside(opened) }, limit = Duration.ofMinutes(12))
        verifyOutside(opened)
    }

    // 저장소를 만들고 등록해 일을 맡길 수 있게 한다. 저장소와 프로젝트의 id를 돌려준다.
    private fun register(count: Int): List<Pair<FakeGitHubApp.Repository, String>> {
        val installation: Long = gitHub.install("octo", accountId = OPERATOR)
        val repositories: List<FakeGitHubApp.Repository> = (1..count).map { number ->
            gitHub.addRepository(installation, "octo/r$number", mapOf("build.gradle.kts" to "", "gradlew" to "#!/bin/sh\ntest \"$1\" = test && test -f README.md\n")).also(gitHub::mergeInGit)
        }
        gitHub.addUser("octo", OPERATOR, admin = repositories.map { it.id }.toSet())
        start()
        waitUntilUp()
        open(LOGIN)
        val registered: List<Pair<FakeGitHubApp.Repository, String>> = repositories.map { repository ->
            val home: String = press(open("/ui/projects/import"), "import-${repository.id}").response.uri().path.removeSuffix("/settings")
            press(open("$home/settings"), "save")
            repository to home.substringAfterLast('/')
        }
        registered.forEach { (_, project) -> real.waitUntil(Duration.ofMinutes(2), "시작하지 못했다: $project") { real.rows("select state from project where id = '$project'").single().single() == "READY" } }
        registered.forEach { (_, project) ->
            send(PageForm(open("/ui/projects/$project/auto-merge"), "mode-save").request(port, "mode" to "MERGE"))
            send(PageForm(open("/ui/projects/$project/auto-merge"), "save").request(port, "scope" to "SMALL_CHANGES"))
        }
        println("저장소 ${registered.size}개를 등록했다")
        return registered
    }

    // 장애를 일으키는 동안 차례로 맡기고, 모두 끝나기를 기다려 확인한다.
    private fun run(works: List<Work>, faults: List<String> = FAULTS) {
        disturb(works.map { it.repository }.distinct(), faults, works.map { work -> { beginGoal(work) } }, ::attend, { unsettled(works) }, { report(works) })
        verify(works)
    }

    // 장애를 일으키는 동안 steps를 차례로 하고, 남은 것이 없기를 기다린다. attend는 그동안 사람이 할 일이다.
    private fun disturb(repositories: List<FakeGitHubApp.Repository>, faults: List<String>, steps: List<() -> Unit>, attend: () -> Unit, findUnsettled: () -> List<String>, report: () -> Unit, limit: Duration = Duration.ofMinutes(5)) {
        repositories.forEach { loseMergeAnswers(it) }
        val deadline: Instant = Instant.now().plusSeconds(seconds)
        val injector: Thread = Thread.ofPlatform().start {
            while (Instant.now().isBefore(deadline)) {
                Thread.sleep(random.nextLong(2500))
                inject(faults.random(random))
            }
            heal()
        }
        steps.forEach { step ->
            step()
            attend()
            val next: Instant = Instant.now().plusMillis(seconds * 700 / steps.size)
            while (Instant.now().isBefore(next)) {
                attend()
                Thread.sleep(300)
            }
        }
        while (injector.isAlive) {
            attend()
            Thread.sleep(300)
        }
        println("일으킨 장애: $injected, 잃은 답: $lost")
        try {
            real.waitUntil(limit, "끝나지 않았다") {
                attend()
                findUnsettled().isEmpty()
            }
        } finally {
            findUnsettled().forEach { println("  남음 $it") }
            report()
        }
        // 끝난 뒤에 더 하는 것이 없는지도 본다.
        Thread.sleep(5000)
    }

    private fun attend() {
        checkBudget()
        answerQuestions()
        forgetLag()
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
            "ade.goal.budget-usd" to "$budget",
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

    private fun inject(fault: String) {
        injected.merge(fault, 1, Int::plus)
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
            "서버 강제 종료", KILL_RUNNING -> {
                if (fault == KILL_RUNNING) waitForAttempt()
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

    // 실행 중인 시도가 생길 때까지 조금 기다린다. 아무 때나 끊으면 대개 실행 중이 아니다.
    private fun waitForAttempt() {
        val limit: Instant = Instant.now().plusSeconds(5)
        while (Instant.now().isBefore(limit) && real.rows("select id from task_attempt where status = 'RUNNING'").isEmpty()) Thread.sleep(50)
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
        val body = """{"instruction":"두 줄을 더한다\nfake-claude: ${work.scenario}"}"""
        val answer: JsonNode = untilAnswered("/api/v1/projects/${work.project}/goals", body, setOf(200, 201), work.scenario)
        work.goal = answer["id"].asString()
    }

    // 상한에 닿은 것은 조금 있다가 답한다. 그사이 새로 실행하는지 본다. 그 밖의 것을 물으면 답하지 않아 끝나지 않는다.
    private fun answerQuestions() = real.rows(
        "select id from inquiry where status = 'OPEN' and subject_kind = 'GOAL' and (question = '$QUESTION' or (question = '${GoalObstacle.BUDGET.question}' and asked_at < utc_timestamp(6) - interval 3 second))",
    ).forEach { (id) ->
        untilAnswered("/inquiries/$id/answer", """{"option":1}""", setOf(200))
    }

    // 최종 결정권자가 할 일. 물은 것마다 한 번 답한다.
    private fun decide(opened: List<OutsidePullRequest>) = opened.filter { it.kind.isAsked }.forEach { pullRequest ->
        real.rows("select i.id from inquiry i join task t on t.id = i.subject_id where i.status = 'OPEN' and t.project_id = '${pullRequest.project}' and t.issue_number = ${pullRequest.number}").forEach { (id) ->
            if (pullRequest.kind != Outside.ASKED_ON_PULL_REQUEST) untilAnswered("/inquiries/$id/answer", """{"option":${if (pullRequest.kind == Outside.DECLINED) 2 else 1}}""", setOf(200, 409))
            else if (pullRequest.repository.comments[pullRequest.number].orEmpty().any { "Q$id" in it } && answered.add(id)) pullRequest.repository.comment(pullRequest.number, "/ade Q$id 1")
        }
    }

    private fun untilAnswered(path: String, body: String, wanted: Set<Int>, idempotencyKey: String? = null, method: String = "POST"): JsonNode {
        val limit: Instant = Instant.now().plus(Duration.ofMinutes(2))
        while (true) {
            try {
                val csrf: JsonNode = json.readTree(browser.send(request("/api/v1/session").build(), HttpResponse.BodyHandlers.ofString()).body())["csrf"]
                val request: HttpRequest.Builder = request(path).header("Content-Type", "application/json").header(csrf["headerName"].asString(), csrf["token"].asString()).method(method, HttpRequest.BodyPublishers.ofString(body))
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
        adjustLag {
            real.jdbcClient.sql("update $table set issue_requested_at = issue_requested_at - interval 3 minute where issue_number is null and issue_requested_at between utc_timestamp(6) - interval 2 minute and utc_timestamp(6) - interval 15 second").update()
        }
    }

    // ---- 확인

    // 언제 보아도 실행 중인 것까지 더해 상한을 넘지 않는다. 얼마를 썼는지 모르는 시도는 쓸 수 있던 만큼이다.
    private fun checkBudget() {
        val over: List<String> = real.jdbcClient.sql(
            """
            select concat_ws(' ', g.id, g.status, g.budget_usd, s.spent) from goal g join (
                select t.goal_id, sum(case when a.status <> 'RUNNING' and a.usage_complete then (select coalesce(sum(u.estimated_cost_usd), 0) from task_attempt_usage u where u.attempt_id = a.id) else a.limit_usd end) as spent
                  from task_attempt a join task t on t.id = a.task_id group by t.goal_id) s on s.goal_id = g.id
             where s.spent > g.budget_usd
            """,
        ).query(String::class.java).list().filterNotNull()
        assertEquals(emptyList<String>(), over, "상한을 넘었다")
    }

    // 상한에 닿아 묻는 동안 시작한 시도가 없고, 더 쓰라고 답한 만큼만 상한이 늘었다.
    private fun verifyBudget(works: List<Work>) {
        val asked = "select i.*, i.subject_id as goal_id from inquiry i where i.subject_kind = 'GOAL' and i.question = '${GoalObstacle.BUDGET.question}'"
        assertEquals(
            emptyList<Any>(),
            real.rows("select concat_ws(' ', t.goal_id, t.id, a.attempt_number, a.started_at, i.id, i.asked_at, i.closed_at) from ($asked) i join task t on t.goal_id = i.goal_id join task_attempt a on a.task_id = t.id where a.started_at > i.asked_at and a.started_at < i.closed_at"),
            "답하기 전에 실행했다",
        )
        works.forEach { work ->
            val raised: Int = countRaises(work)
            val answered: Int = real.rows("select count(*) from ($asked) i where i.goal_id = '${work.goal}' and i.status = 'ANSWERED'").single().single().toInt()
            println("  상한 ${work.goal}: $answered 번 답해 $raised 번 늘렸다")
            assertTrue(raised <= answered) { "답보다 많이 늘렸다: ${work.goal}" }
        }
    }

    private fun unsettled(works: List<Work>): List<String> = works.flatMap { work ->
        val (status, closed) = real.rows("select concat(status, '|', issue_closed_at is not null) from goal where id = '${work.goal}'").single()
        listOfNotNull("${work.repository.name} $status".takeIf { status != "DONE" }, "${work.repository.name} 이슈를 닫지 않음".takeIf { status == "DONE" && (closed != "1" || !work.repository.closedIssues.containsAll(issuesOf(work))) })
    } + real.rows("select id from reply where sent_at is null").map { "답 ${it.single()}" } + real.rows("select id from task where active = 1").map { "작업 ${it.single()}" }

    // 늘린 횟수. 늘릴 때마다 처음의 값만큼 는다.
    private fun countRaises(work: Work): Int = real.rows("select budget_usd div $budget - 1 from goal where id = '${work.goal}' and mod(budget_usd, $budget) = 0").single().single().toInt()

    // Goal의 이슈와 나눈 이슈의 번호.
    private fun issuesOf(work: Work): List<Int> =
        real.rows("select issue_number from goal where id = '${work.goal}' and issue_number is not null union all select issue_number from goal_issue where goal_id = '${work.goal}' and issue_number is not null").map { it.single().toInt() }

    private fun report(works: List<Work>) {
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
        verifyBudget(works)
        assertEquals(works.size, real.rows("select id from goal").size, "같은 key로 여러 번 눌러도 Goal은 하나다")
        works.forEach { work ->
            assertEquals(3, issuesOf(work).distinct().size) { "${work.scenario}: 이슈" }
            assertEquals(if (work.scenario == ASKS) listOf("QUESTION", "ISSUES", "DONE") else listOf("ISSUES", "DONE"), real.rows("select outcome from goal_round where goal_id = '${work.goal}' order by round").map { it.single() }) { work.scenario }
            assertEquals(if (work.scenario == ASKS) listOf(QUESTION) else emptyList(), real.rows("select question from inquiry where subject_id = '${work.goal}' and question <> '${GoalObstacle.BUDGET.question}'").map { it.single() }) { "${work.scenario}: 질문" }
        }
        works.groupBy { it.repository }.forEach { (repository, goals) -> verify(repository, goals) }
        // 장애 때문에 실패한 작업은 없다. 나눈 것은 한 번씩만 실행했다.
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', id, kind, failure_reason) from task where status in ('FAILED', 'CANCELED')"))
        verifyAttempts()
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', goal_id, round, retries) from goal_round where retries > 0"))
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', goal_id, number, retries) from goal_issue where retries > 0 or issue_refusals > 0"))
        real.waitUntil(Duration.ofSeconds(15), "container가 남았다") { real.containers().isEmpty() }
    }

    // 끝낸 것을 또 실행하지 않았다.
    private fun verifyAttempts() =
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', task_id, fix_number) from task_attempt where status = 'SUCCEEDED' group by task_id, fix_number having count(*) > 1"))

    // 저장소 하나에 Goal마다 이슈 셋과 PR 둘이 있고, 두 줄씩 병합했다.
    private fun verify(repository: FakeGitHubApp.Repository, works: List<Work>) {
        assertEquals(repository.createdIssues.sorted(), works.flatMap { issuesOf(it) }.sorted()) { "${repository.name}: GitHub의 이슈와 기록이 다르다" }
        assertEquals(repository.createdIssues, repository.closedIssues)
        assertEquals(works.size * 2, repository.pullRequests.map { it["head"].asString() }.distinct().size)
        assertEquals(works.size * 2, repository.pullRequests.size) { "${repository.name}: PR" }
        assertEquals((1..works.size * 2).toList(), repository.merges.map { it.substringBefore(' ').toInt() }.sorted()) { "${repository.name}: 병합" }
        val lines: List<String> = git.run(gitHub.folderOf(repository.name), "show", "main:fake-claude.txt").trim().lines()
        assertEquals(works.map { it.scenario.substringAfter("goal-of-", "fake-claude가") }.flatMap { listOf(it, it) }, lines.map { it.substringBefore(' ') }.sorted()) { "${repository.name}: 병합한 내용" }
        verifyComments(repository, works.first().project)
    }

    // 달기로 한 댓글이 하나씩 달렸다.
    private fun verifyComments(repository: FakeGitHubApp.Repository, project: String) {
        val posted: List<String> = repository.comments.values.flatten().filter { it.startsWith("<!-- ade:") }.map { it.lines().first() }
        assertEquals(real.rows("select r.id from reply r where r.project_id = '$project'").map { "<!-- ade:${it.single()} -->" }.sorted(), posted.sorted()) { "${repository.name}: 댓글" }
    }

    private fun unsettledOutside(opened: List<OutsidePullRequest>): List<String> = opened.mapNotNull { pullRequest ->
        val wanted: String = if (pullRequest.kind == Outside.DECLINED) "OPEN RETURNED 1" else "MERGED MERGED 0"
        val found: String? = real.rows("select concat_ws(' ', p.state, a.status, coalesce(a.notified like 'declined%', 0)) from task t join pull_request p on p.task_id = t.id left join auto_merge a on a.task_id = t.id where t.project_id = '${pullRequest.project}' and t.issue_number = ${pullRequest.number}").singleOrNull()?.single()
        if (found == wanted) null else "${pullRequest.repository.name} ${pullRequest.number} ${pullRequest.kind} $found"
    } + real.rows("select id from reply where sent_at is null").map { "답 ${it.single()}" }

    private fun reportOutside(opened: List<OutsidePullRequest>) {
        opened.forEach { println("${it.repository.name} ${it.number} ${it.kind}: 병합 ${it.isMerged}, 틀린 commit ${it.wrong?.take(8)}, 댓글 ${it.repository.comments[it.number].orEmpty().size}") }
        print("PR", "select concat_ws(' ', t.repo, t.issue_number, t.status, a.status, left(a.reason, 200)) from task t left join auto_merge a on a.task_id = t.id order by t.repo, t.issue_number")
        print("리뷰", "select concat_ws(' ', t.repo, t.issue_number, f.fix_number, left(f.head_commit, 8), f.result, f.grade, f.deep_for is not null, left(f.report, 100)) from task_fix f join task t on t.id = f.task_id order by t.repo, t.issue_number, f.fix_number")
        print("질문", "select concat_ws(' ', i.id, t.repo, t.issue_number, i.status, i.answer) from inquiry i join task t on t.id = i.subject_id")
        print("시도", "select concat_ws(' ', count(*), what) from (select concat_ws(' ', status, left(failure_reason, 100)) as what from task_attempt) a group by what")
    }

    private fun verifyOutside(opened: List<OutsidePullRequest>) {
        assertEquals(opened.map { "${it.repository.name} ${it.number} REVIEW" }.sorted(), real.rows("select concat_ws(' ', repo, issue_number, kind) from task").map { it.single() }.sorted()) { "PR마다 작업이 하나다" }
        assertEquals(emptyList<Any>(), real.rows("select concat_ws(' ', id, failure_reason) from task where status in ('FAILED', 'CANCELED')"))
        verifyAttempts()
        assertTrue(opened.filter { it.kind == Outside.WAVERING }.all { it.wrong != null }, "틀린 commit을 더하기 전에 병합했다")
        opened.groupBy { it.repository }.forEach { (repository, all) ->
            assertEquals(all.filter { it.kind != Outside.DECLINED }.map { it.number }.sorted(), repository.merges.map { it.substringBefore(' ').toInt() }.sorted()) { "${repository.name}: 병합" }
            val files: List<String> = git.run(gitHub.folderOf(repository.name), "ls-tree", "--name-only", "main").trim().lines()
            all.forEach { pullRequest ->
                assertEquals(pullRequest.isMerged, pullRequest.kind.file in files) { "${repository.name}: ${pullRequest.kind}" }
                if (pullRequest.isMerged) assertEquals(pullRequest.last, git.run(gitHub.folderOf(repository.name), "show", "main:${pullRequest.kind.file}")) { "${repository.name}: ${pullRequest.kind}" }
            }
            verifyComments(repository, all.first().project)
        }
        opened.forEach { pullRequest ->
            val where = "from task t %s where t.project_id = '${pullRequest.project}' and t.issue_number = ${pullRequest.number}"
            val name = "${pullRequest.repository.name} ${pullRequest.kind}"
            // 끊긴 리뷰는 같은 것을 이어서 한다. 새로 리뷰하지 않는다.
            val reviews: List<List<String>> = real.rows("select concat_ws('|', coalesce(f.result, '-'), f.head_commit) ${where.format("join task_fix f on f.task_id = t.id")} order by f.fix_number")
            if (!pullRequest.kind.isWavering) assertEquals(List(if (pullRequest.kind == Outside.LARGE) 2 else 1) { "APPROVED" }, reviews.map { it.first() }) { "$name: 리뷰" }
            // 병합한 내용은 마지막으로 통과시킨 리뷰가 본 것이다.
            val approved: String = reviews.last { it.first() == "APPROVED" }.last()
            if (pullRequest.isMerged) assertEquals(pullRequest.last, git.run(gitHub.folderOf(pullRequest.repository.name), "show", "$approved:${pullRequest.kind.file}")) { "$name: 리뷰한 내용" }
            val questions: List<String> = real.rows("select i.status ${where.format("join inquiry i on i.subject_id = t.id")}").map { it.single() }
            assertEquals(if (pullRequest.kind.isAsked) listOf("ANSWERED") else emptyList(), questions) { "$name: 질문" }
        }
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
        private const val ASKS = "goal-asks"
        private const val KILL_RUNNING = "실행 중에 서버 강제 종료"
        private const val LOGIN = "/oauth2/authorization/github"
        private const val RIGHT = "바르게 고쳤다\n"

        // 가짜 claude가 고칠 것으로 적는 줄.
        private const val WRONG = "틀리게 고쳤다\n"
        private const val QUESTION = "파일의 이름을 무엇으로 할까"
        private val FAULTS: List<String> = listOf(
            "DB 끊김", "DB 순간 끊김", "DB 답 잃음", "DB 멈춤", "GitHub 끊김", "GitHub 답 모두 잃음", "GitHub 멈춤", "GitHub 502", "GitHub 가끔 502", "GitHub 한도", "GitHub 느림", "GitHub 이상한 답",
            "쓴 답 잃음", "쓴 답 잃음", "쓴 답 잃음", "서버 강제 종료", "서버 강제 종료",
        )
    }
}

// 서버와 시각 보정이 같은 행을 잠그면 MySQL이 취소한 보정문만 다시 실행합니다.
internal fun adjustLag(update: () -> Unit) {
    repeat(2) {
        try {
            update()
            return
        } catch (e: CannotAcquireLockException) {
            if (!isDeadlock(e)) throw e
        }
    }
    update()
}
