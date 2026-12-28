package com.ade

import com.ade.domain.AgentContainers
import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.storage.AgentLauncher
import com.ade.storage.CommandLine
import com.ade.storage.FakeAnthropic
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.util.FileSystemUtils
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

// 접수부터 PR까지 서버의 코드를 그대로 쓴다. 바꾼 것은 다섯이다.
// claude와 codex는 가짜 script, container는 바로 실행, GitHub API와 Anthropic API는 이 컴퓨터의 HTTP 서버, 대상 저장소는 임시 폴더의 git 저장소다.
@Tag("db")
@Import(MySqlTestConfiguration::class, EndToEndTest.LocalAgentConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EndToEndTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json: JsonMapper = JsonMapper.builder().build()

    @BeforeEach
    fun registerAgent() {
        // 앞의 테스트가 연 PR을 더 따라가지 않게 한다. PR의 번호가 1부터 다시 시작한다.
        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = utc_timestamp(6) where state = 'OPEN'").update()
        gitHub.pullRequests.clear()
        gitHub.changes.clear()
        gitHub.comments.clear()
        gitHub.headOf = { git.run(origin, "rev-parse", it).trim() }
        gitHub.mergeableOf = { true }
        gitHub.datesPullRequestComments = false
        gitHub.ciOf = { "success" }
        val agent: JsonNode = put("/agents/kotlin-backend", """{"model":"some-model","resources":["claude-main"]}""")
        assertEquals(1, agent["version"].asInt(), agent.toString())
    }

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
        listOf("이슈 #12", "- `.`에서 `ls fake-*.txt`", "입력 200, 출력 40", "fake-claude.txt를 고쳤다").forEach {
            assertTrue(it in body, "$it\n$body")
        }

        // 기준 branch의 commit 위에 commit 하나가 있고, agent가 고친 파일만 들었다.
        assertEquals("이슈 #12|spring-ade", subjects(branch, "-1").single())
        assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "$branch^"))
        assertEquals("fake-claude.txt", git.run(origin, "diff", "--name-only", "develop", branch).trim())
        assertFalse(root.resolve("ade/tasks/${task["id"].asString()}").exists())
        assertEquals(setOf<String?>("Bearer ${FakeGitHub.TOKEN}"), gitHub.authorizations)

        // 사람이 병합하면 서버가 알아챈다.
        gitHub.changes[1] = mapOf("merged_at" to "2100-01-01T00:00:00Z")
        val merged: JsonNode = waitFor("/tasks/${task["id"].asString()}") { it["pullRequest"]["state"].asString() == "MERGED" }
        assertEquals("1 2100-01-01T00:00:00Z", "${merged["pullRequest"]["number"]} ${merged["pullRequest"]["endedAt"].asString()}")
    }

    @Test
    @DisplayName("PR의 CI가 실패하면 로그를 agent에 넘겨 고치고, 같은 PR에 commit을 하나 더한다")
    fun fixesFailedCi() {
        gitHub.issues[18] = "할 일\n\nfake-claude: success"
        gitHub.ciLog = "LoginTest 실패\n##[error]Process completed with exit code 1."
        // 처음 push한 commit만 실패한다.
        gitHub.ciOf = { commit -> if (git.run(origin, "rev-list", "--count", "develop..$commit").trim() == "1") "failure" else "success" }

        val id: String = submit(issue = 18)["id"].asString()
        val task: JsonNode = waitFor("/tasks/$id") { it["pullRequest"]["ciStatus"]?.asString() == "PASSED" }

        assertEquals("PR_OPENED", task["status"].asString(), task.toString())
        assertEquals("build PUSHED", task["fixes"].single().let { "${it["failedJobs"].asString()} ${it["result"].asString()}" })
        assertEquals(1, gitHub.pullRequests.size)
        assertEquals(
            listOf("CI 실패를 고친다 (이슈 #18)|spring-ade", "이슈 #18|spring-ade"),
            subjects("develop..ade/task-$id"),
        )
        assertEquals("0", task["pullRequest"]["personCommits"].toString())
        assertEquals(setOf<String?>(null), gitHub.logAuthorizations)
        assertFalse(root.resolve("ade/tasks/$id").exists())
    }

    @Test
    @DisplayName("PR에 댓글로 시키면 같은 PR에 commit을 하나 더하고 댓글로 답한다")
    fun fixesReviewRequest() {
        gitHub.issues[19] = "할 일\n\nfake-claude: success"
        val id: String = submit(issue = 19)["id"].asString()
        val number: Int = waitFor("/tasks/$id") { it["pullRequest"]["number"] != null }["pullRequest"]["number"].asInt()

        gitHub.comment(number, "/ade 이름을 바꿔 줘")
        val task: JsonNode = waitFor("/tasks/$id") { it["fixes"].any { fix -> fix["result"].asString("") == "PUSHED" } && gitHub.comments[number]?.size == 2 }

        assertEquals("REVIEW ${FakeGitHub.PR_URL}/$number#issuecomment-0 octo", task["fixes"].single().let { "${it["kind"].asString()} ${it["requestUrl"].asString()} ${it["requestedBy"].asString()}" })
        assertEquals(listOf("댓글로 시킨 것을 고친다 (이슈 #19)|spring-ade", "이슈 #19|spring-ade"), subjects("develop..ade/task-$id"))
        assertTrue("fake-claude.txt를 고쳤다" in gitHub.comments.getValue(number).last(), gitHub.comments.toString())
    }

    @Test
    @DisplayName("이슈와 PR의 댓글에 붙인 그림을 agent가 본다. 그림을 둔 서버에는 token을 보내지 않는다")
    fun showsPictures() {
        val (first: String, second: String) = listOf(1, 2).map { "00000000-0000-4000-8000-00000000000$it" }
        gitHub.pictures[first] = "GIF89a-first".toByteArray()
        gitHub.pictures[second] = "GIF87a-second".toByteArray()
        gitHub.issues[29] = "이렇게 나온다\n\n![화면](https://github.com/user-attachments/assets/$first)\n\nfake-claude: sees-pictures"
        val id: String = submit(issue = 29)["id"].asString()
        val number: Int = waitFor("/tasks/$id") { it["pullRequest"]["number"] != null }["pullRequest"]["number"].asInt()
        assertTrue("본 그림: 그림 1 image/gif R0lGODlh" in gitHub.pullRequests.single()["body"].asString(), gitHub.pullRequests.toString())

        gitHub.comment(number, "/ade 이렇게 바꿔 줘 ![그린 것](https://github.com/user-attachments/assets/$second)")
        waitFor("/tasks/$id") { it["fixes"].any { fix -> fix["result"].asString("") == "PUSHED" } && gitHub.comments[number]?.size == 2 }

        assertTrue("본 그림: 그림 1 image/gif R0lGODdh,그림 2 image/gif R0lGODlh" in gitHub.comments.getValue(number).last(), gitHub.comments.toString())
        assertEquals(setOf<String?>(null), gitHub.pictureAuthorizations)
    }

    @Test
    @DisplayName("다른 PR이 먼저 병합되어 충돌하면 알아채고, PR에 /ade라고 쓰면 기준 branch를 합쳐 충돌을 푼다")
    fun resolvesConflict() {
        gitHub.datesPullRequestComments = true
        gitHub.mergeableOf = { runCatching { git.run(origin, "merge-tree", "--write-tree", "develop", it) }.isSuccess }
        val (first: String, second: String) = listOf(27, 28).map { issue ->
            gitHub.issues[issue] = "할 일\n\nfake-claude: conflicts"
            submit(issue)["id"].asString().also { id -> waitFor("/tasks/$id") { it["pullRequest"]["ciStatus"]?.asString() == "PASSED" } }
        }
        val number: Int = get("/tasks/$second")["pullRequest"]["number"].asInt()
        assertFalse(get("/tasks/$second")["pullRequest"]["conflicted"].asBoolean())
        val lines: List<String> = listOf(first, second).flatMap { git.run(origin, "show", "ade/task-$it:fake-claude.txt").trim().lines() }

        git.run(origin, "update-ref", "refs/heads/develop", "ade/task-$first")
        gitHub.changes[number - 1] = mapOf("merged_at" to "2100-01-01T00:00:00Z")
        waitFor("/tasks/$second") { it["pullRequest"]["conflicted"].asBoolean() }
        gitHub.comment(number, "/ade")
        val task: JsonNode = waitFor("/tasks/$second") { it["fixes"].any { fix -> fix["result"].asString("") == "PUSHED" } && !it["pullRequest"]["conflicted"].asBoolean() }

        assertEquals("PR_OPENED 0", "${task["status"].asString()} ${task["pullRequest"]["personCommits"]}", task.toString())
        assertEquals(lines.toSet(), git.run(origin, "show", "ade/task-$second:fake-claude.txt").trim().lines().toSet())
        assertEquals(
            listOf("기준 브랜치(develop)를 합치고 댓글로 시킨 것을 고친다 (이슈 #28)|spring-ade", "이슈 #28|spring-ade"),
            subjects("develop..ade/task-$second"),
        )
        assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "ade/task-$second^2"))
        assertFalse(root.resolve("ade/tasks/$second").exists())
    }

    @Test
    @DisplayName("이슈에 댓글로 맡기면 맡았다고 답하고, PR을 열면 그 주소로 답한다. 바꿀 것이 없었으면 이유로 답한다")
    fun takesIssueComments() {
        waitUntil("서버가 저장소를 아직 보지 않았다") { jdbcClient.sql("select count(*) from issue_watch").query(Int::class.java).single() == 1 }
        gitHub.issues[24] = "할 일\n\nfake-claude: success"
        gitHub.issues[25] = "할 일\n\nfake-claude: no-changes"
        gitHub.comment(24, "/ade 이름을 줄인다")
        gitHub.comment(25, "/ade")

        waitUntil("답이 달리지 않았다") { listOf(24, 25).all { gitHub.comments.getValue(it).size == 3 } }

        val id: String = jdbcClient.sql("select id from task where issue_number = 24").query(String::class.java).single().orEmpty()
        assertEquals("PR_OPENED 이름을 줄인다", get("/tasks/$id").let { "${it["status"].asString()} ${it["instruction"].asString()}" })
        val (accepted: String, opened: String) = gitHub.comments.getValue(24).drop(1)
        assertTrue("맡았다" in accepted && id in accepted, accepted)
        assertTrue(FakeGitHub.PR_URL in opened, opened)
        assertTrue("이미 되어 있어 바꿀 것이 없다" in gitHub.comments.getValue(25).last(), gitHub.comments.toString())
    }

    @Test
    @DisplayName("이어서 맡긴 작업은 앞의 PR이 병합될 때마다, 병합된 기준 branch에서 차례로 시작한다")
    fun runsTasksInOrder() {
        val ids: MutableList<String> = mutableListOf()
        (21..23).forEach { issue ->
            gitHub.issues[issue] = "할 일\n\nfake-claude: success"
            val after: String = ids.lastOrNull()?.let { ""","after":"$it"""" }.orEmpty()
            ids += post("/tasks", """{"repo":"octo/sample","issue":$issue$after}""")["id"].asString()
        }

        mergeInOrder(ids)
        assertEquals(3, gitHub.pullRequests.size)
    }

    @Test
    @DisplayName("Codex 에이전트에 맡겨도 PR까지 열린다. 비용은 서버가 가격표로 계산해 남긴다")
    fun opensPullRequestWithCodex() {
        gitHub.issues[16] = "할 일\n\nfake-codex: success"
        put("/agents/codex", """{"executor":"CODEX_CLI","model":"gpt-6.2-sol","resources":["openai-key"],"allowedTools":["Read","Edit"]}""")

        val id: String = post("/tasks", """{"repo":"octo/sample","issue":16,"agent":"codex"}""")["id"].asString()
        val task: JsonNode = waitFor("/tasks/$id", ENDED)

        assertEquals("PR_OPENED", task["status"].asString(), task.toString())
        assertEquals("fake-codex.txt", git.run(origin, "diff", "--name-only", "develop", "ade/task-$id").trim())
        val attempt: JsonNode = task["attempts"][0]
        assertEquals("openai-key codex", "${attempt["resource"].asString()} ${attempt["agent"].asString()}", task.toString())
        assertEquals("gpt-6.2-sol 160 0.000778", attempt["usage"]["models"].single().let { "${it["model"].asString()} ${it["inputTokens"]} ${it["estimatedCostUsd"].decimalValue().stripTrailingZeros().toPlainString()}" })
    }

    @Test
    @DisplayName("Claude의 한도에 걸린 작업을 Codex 에이전트가 처음부터 이어 맡아 PR까지 연다")
    fun handsOverToCodex() {
        gitHub.issues[17] = "할 일\n\nfake-claude: limit\nfake-codex: success"
        put("/agents/codex", """{"executor":"CODEX_CLI","model":"gpt-6.2-sol","resources":["openai-key"],"allowedTools":["Read","Edit"]}""")
        put("/agents/claude", """{"model":"some-model","resources":["claude-main"],"fallback":"codex"}""")

        val id: String = post("/tasks", """{"repo":"octo/sample","issue":17,"agent":"claude"}""")["id"].asString()
        val task: JsonNode = waitFor("/tasks/$id", ENDED)
        // 다른 테스트가 claude-main을 쓸 수 있게, 한도에 걸린 것을 지난 일로 만든다.
        jdbcClient.sql("update task_attempt set finished_at = finished_at - interval 1 day where task_id = ? and status = 'LIMIT_EXCEEDED'").param(id).update()
        jdbcClient.sql("update task_attempt_quota q join task_attempt a on a.id = q.attempt_id set q.finished_at = a.finished_at where a.task_id = ?").param(id).update()

        assertEquals("PR_OPENED claude", "${task["status"].asString()} ${task["agent"].asString()}", task.toString())
        assertEquals(
            listOf("claude claude-main LIMIT_EXCEEDED", "codex openai-key SUCCEEDED"),
            task["attempts"].values().map { "${it["agent"].asString()} ${it["resource"].asString()} ${it["status"].asString()}" },
        )
        assertEquals("fake-codex.txt", git.run(origin, "diff", "--name-only", "develop", "ade/task-$id").trim())
    }

    @Test
    @DisplayName("agent가 고친 것이 없으면 push하지 않고 NO_CHANGES로 끝내며, 마지막 응답에서 이유를 볼 수 있다")
    fun endsWithoutChanges() {
        gitHub.issues[13] = "할 일\n\nfake-claude: no-changes"

        val task: JsonNode = runToEnd(issue = 13)

        assertEquals("NO_CHANGES", task["status"].asString(), task.toString())
        assertEquals("이미 되어 있어 바꿀 것이 없다", task["attempts"][0]["finalResponse"].asString())
        assertEquals("", git.run(origin, "branch", "--list", "ade/task-${task["id"].asString()}"))
        assertEquals("UNCONFIRMED", task["noChange"]["result"].asString(), task.toString())

        // 근거를 적었으면 실제 git에서 찾아 없는 것은 빼고, 남은 것에 맞는 검증을 돌린다. 여기의 검증은 파일이 있는지만 보므로 지어낸 근거가 섞인 말을 확인해 주지 못한다.
        // 검증이 찾는 파일을 직접 넣는다. 다른 테스트가 병합해 둔 것에 기대지 않는다.
        git.run(origin, "reset", "--quiet", "--hard")
        origin.resolve("fake-no-change.txt").writeText("이미 있다")
        git.run(origin, "add", "fake-no-change.txt")
        git.run(origin, "-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "--quiet", "-m", "fake")
        gitHub.issues[29] = "할 일\n\nfake-claude: already-done"
        val claimed: JsonNode = runToEnd(issue = 29)
        val noChange: JsonNode = claimed["noChange"]
        assertEquals("UNCONFIRMED [\"README.md:1 있다\"]", "${noChange["result"].asString()} ${noChange["evidence"]}", claimed.toString())
        assertTrue("뺐습니다: none.md:1 있다" in noChange["note"].asString(), claimed.toString())
        assertEquals("ls fake-*.txt", claimed["attempts"][0]["checks"].single()["command"].asString(), claimed.toString())
    }

    @Test
    @DisplayName("실행 중에 취소하면 agent를 멈추고, push하지 않고, 그때까지 쓴 token을 남긴다")
    fun cancelsRunningAgent() {
        gitHub.issues[14] = "할 일\n\nfake-claude: slow"
        val id: String = submit(issue = 14)["id"].asString()
        waitUntil("agent가 뜨지 않았다") { root.resolve("ade/tasks/$id/fake-claude.started").exists() }

        send(HttpRequest.newBuilder(uri("/tasks/$id/cancel")).POST(HttpRequest.BodyPublishers.noBody()))
        val task: JsonNode = waitFor("/tasks/$id", ENDED)

        assertEquals("CANCELED CANCELED", "${task["status"].asString()} ${task["attempts"][0]["status"].asString()}", task.toString())
        assertTrue(task["attempts"][0]["usage"]["complete"].asBoolean(), task.toString())
        assertEquals("", git.run(origin, "branch", "--list", "ade/task-$id"))
        assertFalse(root.resolve("ade/tasks/$id").exists())
    }

    @Test
    @DisplayName("이슈를 분석해 받은 제안을 맡기면 PR까지 열린다. 버린 제안은 작업이 되지 않는다")
    fun opensPullRequestFromAnalysis() {
        gitHub.issues[15] = "나눌 일\n\nfake-claude: success"
        put("/agents/analyst", """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["anthropic-key"],"budgetUsd":1}""")
        // README.md를 읽고 제안 둘을 낸다.
        anthropic.behavior = { request ->
            val first: Boolean = request["messages"].size() == 1
            FakeAnthropic.message("tool_use", if (first) FakeAnthropic.toolUse("t1", "read_file", mapOf("path" to "README.md")) else FakeAnthropic.toolUse("t2", "submit_plan", PLAN))
        }

        val id: String = post("/analyses", """{"repo":"octo/sample","issue":15,"agent":"analyst"}""")["id"].asString()
        val analysis: JsonNode = waitFor("/analyses/$id", ENDED)
        assertEquals("SUCCEEDED 2", "${analysis["status"].asString()} ${analysis["proposals"].size()}", analysis.toString())
        val accepted: JsonNode = post("/analyses/$id/proposals/1/accept", "{}")
        post("/analyses/$id/proposals/2/discard", "{}")
        val task: JsonNode = waitFor("/tasks/${accepted["id"].asString()}", ENDED)

        assertEquals("PR_OPENED docs 설명을 고친다", "${task["status"].asString()} ${task["scope"].asString()} ${task["instruction"].asString()}", task.toString())
        assertEquals(1, gitHub.pullRequests.count { it["head"].asString() == "ade/task-${task["id"].asString()}" })
        val decided: JsonNode = send(HttpRequest.newBuilder(uri("/analyses/$id")))["proposals"]
        assertEquals(listOf("ACCEPTED ${task["id"].asString()}", "DISCARDED null"), decided.values().map { "${it["decision"].asString()} ${it["taskId"].takeUnless { id -> id.isNull }?.asString()}" })
    }

    @Test
    @DisplayName("분석이 물은 것에 답하고 제안 셋을 맡기면, 답이 agent에 전해지고 앞의 PR이 병합될 때마다 차례로 시작한다")
    fun runsProposalsInOrder() {
        gitHub.issues[26] = "차례로 할 일\n\nfake-claude: prompt"
        put("/agents/analyst", """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["anthropic-key"],"budgetUsd":1}""")
        anthropic.behavior = { FakeAnthropic.message("tool_use", FakeAnthropic.toolUse("t1", "submit_plan", ORDERED_PLAN)) }

        val id: String = post("/analyses", """{"repo":"octo/sample","issue":26,"agent":"analyst"}""")["id"].asString()
        val question: JsonNode = waitFor("/analyses/$id", ENDED)["questions"].single()
        assertEquals("주소를 무엇으로 할까 1", "${question["question"].asString()} ${question["recommended"]}")
        post("/analyses/$id/questions/1/answer", """{"option":2}""")
        val ids: List<String> = (1..3).map { post("/analyses/$id/proposals/$it/accept", "{}")["id"].asString() }

        mergeInOrder(ids) { assertTrue("- 주소를 무엇으로 할까\n  답: /files" in git.run(origin, "show", "ade/task-$it:fake-claude.txt")) }
    }

    // 앞의 것부터 PR이 열리기를 기다려 병합한다. 그때까지 뒤의 작업은 시작하지 않아야 한다.
    private fun mergeInOrder(ids: List<String>, check: (String) -> Unit = {}) = ids.forEachIndexed { index, id ->
        val task: JsonNode = waitFor("/tasks/$id") { it["pullRequest"]["number"] != null }
        assertEquals(git.run(origin, "rev-parse", "develop"), git.run(origin, "rev-parse", "ade/task-$id^"))
        check(id)
        ids.drop(index + 1).forEach { assertEquals("QUEUED 0", get("/tasks/$it").let { later -> "${later["status"].asString()} ${later["attempts"].size()}" }) }
        git.run(origin, "update-ref", "refs/heads/develop", "ade/task-$id")
        gitHub.changes[task["pullRequest"]["number"].asInt()] = mapOf("merged_at" to "2100-01-01T00:00:00Z")
    }

    // commit의 제목과 쓴 사람. 첫 commit의 제목은 번호만 남긴다. 이슈의 제목은 따로 읽어, 그 전에 push하면 없다.
    private fun subjects(vararg range: String): List<String> =
        git.run(origin, "log", "--format=%s|%an", *range).trim().lines().map { it.replace(Regex("""^(?:제목 \(이슈 #(\d+)\)|이슈 #(\d+) 작업)"""), "이슈 #$1$2") }

    // 접수하고 끝난 상태가 될 때까지 조회한다.
    private fun runToEnd(issue: Int): JsonNode = waitFor("/tasks/${submit(issue)["id"].asString()}", ENDED)

    private fun submit(issue: Int): JsonNode = post("/tasks", """{"repo":"octo/sample","issue":$issue}""")

    private fun post(path: String, body: String): JsonNode =
        send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)))

    private fun get(path: String): JsonNode = send(HttpRequest.newBuilder(uri(path)))

    private fun put(path: String, body: String): JsonNode =
        send(HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body)))

    private fun waitFor(path: String, condition: (JsonNode) -> Boolean): JsonNode {
        val deadline: Instant = Instant.now().plus(Duration.ofSeconds(30))
        while (true) {
            val found: JsonNode = send(HttpRequest.newBuilder(uri(path)))
            if (condition(found)) return found
            assertTrue(Instant.now().isBefore(deadline), "기다린 상태가 되지 않았다: $found")
            Thread.sleep(50)
        }
    }

    private fun waitUntil(message: String, condition: () -> Boolean) {
        val deadline: Instant = Instant.now().plus(Duration.ofSeconds(30))
        while (!condition()) {
            assertTrue(Instant.now().isBefore(deadline), message)
            Thread.sleep(50)
        }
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

            override fun prepare(runtime: AgentRuntime, cancel: CancelSignal) {}

            override fun removeUnused() {}

            override fun removeAll(): Int = 0
        }
    }

    companion object {
        private val ENDED: (JsonNode) -> Boolean = { it["status"].asString() !in listOf("QUEUED", "RUNNING", "PUSHED") }

        private val git = CommandLine("git", Duration.ofMinutes(1))
        private val root: Path = Files.createTempDirectory("ade-end-to-end")
        private val origin: Path = root.resolve("remote/octo/sample.git")
        private val gitHub = FakeGitHub()
        private val anthropic = FakeAnthropic()

        private val PLAN: Map<String, Any> = mapOf(
            "summary" to "둘로 나눈다",
            "questions" to emptyList<Any>(),
            "proposals" to listOf("docs" to "설명을 고친다", "build" to "build를 고친다").map { (scope, instruction) ->
                mapOf("scope" to scope, "instruction" to instruction, "reason" to "따로 볼 수 있다", "evidence_files" to listOf("README.md"))
            },
        )

        // 앞의 것이 병합되어야 다음 것을 하는 작업 셋과 질문 하나.
        private val ORDERED_PLAN: Map<String, Any> = mapOf(
            "summary" to "차례로 셋이다",
            "questions" to listOf(mapOf("question" to "주소를 무엇으로 할까", "options" to listOf("/downloads", "/files"), "recommended" to 1, "reason" to "이름이 같다")),
            "proposals" to listOf("table", "api", "web").mapIndexed { index, scope ->
                mapOf("scope" to scope, "instruction" to "$scope 고치기", "reason" to "차례가 있다", "evidence_files" to listOf("README.md")) + if (index > 0) mapOf("after" to index) else emptyMap()
            },
        )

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
                "ade.worker.min-free-disk" to "0B",
                "ade.worker.interval" to "50ms",
                "ade.worker.pull-request-interval" to "100ms",
                "ade.workspace.root" to root.resolve("ade").toString(),
                "ade.anthropic.api-url" to anthropic.url,
                "ade.github.api-url" to gitHub.url,
                "ade.github.picture-url" to gitHub.pictureUrl,
                "ade.github.git-url" to root.resolve("remote").toUri().toString().trimEnd('/'),
                "ade.github.token" to FakeGitHub.TOKEN,
                "ade.repositories[0].name" to "octo/sample",
                "ade.repositories[0].base-branch" to "develop",
                "ade.repositories[0].checks[0].paths[0]" to ".",
                "ade.repositories[0].checks[0].run" to "ls fake-*.txt",
            ).forEach { (name, value) -> registry.add(name) { value } }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            gitHub.close()
            anthropic.close()
            FileSystemUtils.deleteRecursively(root)
        }
    }
}
