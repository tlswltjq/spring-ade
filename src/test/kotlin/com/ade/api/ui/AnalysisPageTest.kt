package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.testAgent
import com.ade.testAnalyst
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.util.HtmlUtils

// 이슈 분석의 목록과 상세 화면, 거기서 질문에 답하고 제안을 고르는 것.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AnalysisPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val client = PageClient(port)

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("analysis_question", "analysis_proposal", "analysis", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAnalyst())
        registerAgent.execute(testAgent(resource = "claude-main"))
        registerAgent.execute(testAgent(name = "other", resource = "claude-main"))
    }

    @Test
    @DisplayName("분석을 새 것부터 보여 주고, 사람이 할 일을 적는다. 고를 제안이 남은 것만 거를 수 있다")
    fun lists() {
        assertTrue("여기에 보여 줄 분석이 없습니다." in client.get("/ui/analyses").text)
        assertTrue("고를 제안이 남은 분석이 없습니다." in client.get("/ui/analyses?undecided=true").text)

        analysis("ana_1", 1, "SUCCEEDED", minutesAgo = 5, summary = "\n<b>첫 줄</b>\n둘째 줄")
        proposal("ana_1", 1)
        proposal("ana_1", 2)
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = utc_timestamp(6) where proposal_number = 1").update()
        question("ana_1", 1)
        analysis("ana_2", 2, "SUCCEEDED", minutesAgo = 4, summary = "이미 됐다")
        question("ana_2", 1)
        analysis("ana_3", 3, "FAILED", minutesAgo = 3, failure = "금액 상한")
        analysis("ana_4", 4, "RUNNING", minutesAgo = 2)
        jdbcClient.sql("update analysis set cancel_requested = true where id = 'ana_4'").update()
        analysis("ana_5", 5, "SUCCEEDED", minutesAgo = 1, summary = "하나로 맡긴다")
        proposal("ana_5", 1)
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = utc_timestamp(6) where analysis_id = 'ana_5'").update()

        val page: Page = client.get("/ui/analyses")

        assertEquals(
            listOf(
                "octo/sample #5 하나로 맡긴다 Decided analyst 1분 전",
                "octo/sample #4 Canceling Running analyst 2분 전",
                "octo/sample #3 금액 상한 Failed analyst 3분 전",
                "octo/sample #2 이미 됐다 이슈에 적을 답 1개 No proposals analyst 4분 전",
                "octo/sample #1 <b>첫 줄</b> 제안 2개 가운데 1개가 남음, 답할 질문 1개 Needs decision analyst 5분 전",
            ),
            page.lines.filter { "octo/sample" in it },
        )
        assertEquals("/ui/analyses/ana_1", page.href("ana_1"))
        assertTrue("All Needs decision 1" in page.lines)
        assertEquals(listOf("octo/sample #1"), client.get("/ui/analyses?undecided=true").lines.filter { "octo/sample" in it }.map { it.substringBefore(" <b>") })
        assertEquals(400, client.get("/ui/analyses?undecided=x").response.statusCode())
    }

    @Test
    @DisplayName("한 쪽에 50개씩 보여 준다. 거른 것은 쪽을 넘겨도 거른 채다")
    fun pages() {
        repeat(51) {
            analysis("ana_$it", it + 1, "SUCCEEDED", minutesAgo = it + 1)
            proposal("ana_$it", 1)
        }
        val first: Page = client.get("/ui/analyses?undecided=true")
        assertEquals(50, first.lines.count { "octo/sample" in it })
        assertEquals("/ui/analyses?undecided=true&page=2", first.href("next"))
        val second: Page = client.get(first.href("next"))
        assertEquals("octo/sample #51 제안 1개 가운데 1개가 남음 Needs decision analyst 51분 전", second.lines.single { "octo/sample" in it })
        assertEquals("/ui/analyses?undecided=true", second.href("previous"))
        assertFalse("id=\"next\"" in second.html)
        assertEquals("/ui/analyses?page=2", client.get("/ui/analyses?page=0").href("next"))
    }

    @Test
    @DisplayName("제안과 이유, 근거 파일을 보여 준다. 모델의 글에 든 HTML은 글자로만 보인다. 앞의 제안을 정해야 뒤의 제안을 맡길 수 있다")
    fun shows() {
        analysis("ana_1", 7, "SUCCEEDED", summary = "<script>alert(1)</script>")
        jdbcClient.sql(
            "update analysis set commit_id = '1234567890', model_calls = 3, tool_calls = 4, usage_complete = false, input_tokens = 1000, output_tokens = 1, cache_read_tokens = 0, cache_write_tokens = 0, " +
                "estimated_cost_usd = 0.5, charged_usd = 1.2, resource_name = 'anthropic-key', resource_reason = '이유', agent_version = 1, model = 'm1', started_at = created_at, finished_at = created_at + interval 90 second",
        ).update()
        proposal("ana_1", 1, scope = null, instruction = "<b>고친다</b>", files = """["src/한글 [a].kt"]""")
        proposal("ana_1", 2, after = 1)

        val page: Page = client.get("/ui/analyses/ana_1")

        assertEquals(200, page.response.statusCode())
        assertTrue("<script>alert(1)</script>" in page.lines)
        assertTrue("<b>고친다</b>" in page.lines)
        assertFalse("<script>alert" in page.html || "<b>고친다" in page.html)
        assertTrue("Entire issue" in page.text)
        assertEquals("https://github.com/octo/sample/blob/1234567890/src/%ED%95%9C%EA%B8%80%20%5Ba%5D.kt", page.href("proposal-1-file-1"))
        assertEquals("Tokens 1,001 , est. $0.50 다 세지 못해 실제로는 더 썼을 수 있습니다.", page.line("Tokens"))
        assertEquals("Charged $1.20", page.line("Charged"))
        assertEquals("Agent analyst v1, m1", page.line("Agent analyst"))
        assertEquals("Duration 1분", page.line("Duration"))
        assertTrue("Proposal 1의 PR이 병합된 뒤에 시작합니다." in page.lines)
        assertTrue("Proposal 1부터 맡기거나 버려야 맡길 수 있습니다." in page.lines)
        assertEquals(listOf("proposal-1-accept", "proposal-1-discard", "proposal-2-discard"), buttons(page))
        // 서버에서는 글자 browser(w3m)로 본다. form 속성을 몰라, 버튼이 form 안에 있어야 눌린다.
        assertTrue("proposal-1-accept" in page.html.substringAfter("proposals/1/accept").substringBefore("</form>"))
        assertTrue("<option value=\"kotlin-backend\" selected=\"selected\">kotlin-backend (default)</option>" in page.html)
        // 분석을 맡는 에이전트는 작업을 맡지 못한다.
        assertFalse("<option value=\"analyst\"" in page.html)

        assertEquals("302 /ui/analyses/ana_1", post("proposals/1/discard"))
        val after: Page = client.get("/ui/analyses/ana_1")
        assertFalse("PR이 병합된 뒤에" in after.text)
        assertEquals(listOf("proposal-2-accept", "proposal-2-discard"), buttons(after))
        assertEquals(404, client.get("/ui/analyses/none").response.statusCode())
    }

    @Test
    @DisplayName("고치지 않고 맡기면 browser가 줄바꿈을 바꿔 보내도 ACCEPTED, 고치면 EDITED다. 맡긴 뒤에는 작업으로 간다")
    fun accepts() {
        analysis("ana_1", 7, "SUCCEEDED")
        listOf("a", "b", "c").forEachIndexed { index, scope -> proposal("ana_1", index + 1, scope = scope, instruction = "\n첫 줄\n둘째 줄\n") }
        proposal("ana_1", 4, scope = null)

        // browser는 맨 앞의 줄바꿈을 버리고 나머지를 CRLF로 보낸다.
        assertEquals("302 /ui/analyses/ana_1#proposal-1", post("proposals/1/accept", "agent" to "kotlin-backend", "scope" to "a", "instruction" to "첫 줄\r\n둘째 줄\r\n"))
        assertEquals("302 /ui/analyses/ana_1#proposal-2", post("proposals/2/accept", "agent" to "other", "scope" to "b", "instruction" to "첫 줄\r\n고친 줄"))
        assertEquals("302 /ui/analyses/ana_1#proposal-3", post("proposals/3/accept", "agent" to "other", "scope" to "c2", "instruction" to "첫 줄\r\n둘째 줄\r\n"))
        assertEquals("302 /ui/analyses/ana_1#proposal-4", post("proposals/4/accept", "agent" to "other", "scope" to "", "instruction" to "고친다"))

        assertEquals(
            listOf("ACCEPTED|a|\n첫 줄\n둘째 줄\n|kotlin-backend", "EDITED|b|첫 줄\n고친 줄|other", "EDITED|c2|\n첫 줄\n둘째 줄\n|other", "ACCEPTED||고친다|other"),
            jdbcClient.sql("select concat_ws('|', p.decision, t.scope, t.instruction, t.agent_name) from analysis_proposal p join task t on t.id = p.task_id order by p.proposal_number").query(String::class.java).list(),
        )
        val page: Page = client.get("/ui/analyses/ana_1")
        assertEquals(emptyList<String>(), buttons(page))
        assertEquals(listOf("Proposal 1", "Proposal 2", "Proposal 3", "Proposal 4"), page.lines.filter { Regex("Proposal \\d").matches(it) })
        assertEquals(listOf("a Accepted 방금 View task", "b Accepted with edits 방금 View task"), page.lines.filter { it.endsWith("View task") }.take(2))
        assertEquals(200, client.get(page.href("proposal-1-task")).response.statusCode())
    }

    @Test
    @DisplayName("거절되면 고친 것이 남은 채 이유가 보이고, 스스로 새로 고치지 않는다. 제안은 정하지 않은 채다")
    fun keepsEditsWhenRejected() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1, scope = "a")
        proposal("ana_1", 2, scope = "b", after = 1)
        listOf(
            Triple("other", "", "고친다") to "400 Scope는 영문 소문자",
            Triple("other", "한글", "고친다") to "400 Scope는 영문 소문자",
            Triple("other", "a", " ") to "400 Scope는 영문 소문자",
            Triple("other", "a", "가".repeat(4001)) to "400 Scope는 영문 소문자",
            Triple("none", "a", "<b>고친 것</b>") to "422 작업을 맡을 에이전트를 고릅니다.",
        ).forEach { (values, expected) ->
            val (agent: String, scope: String, instruction: String) = values
            val page: Page = send("proposals/1/accept", "agent" to agent, "scope" to scope, "instruction" to instruction)
            assertTrue("${page.response.statusCode()} ${alert(page)}".startsWith(expected), "${page.response.statusCode()} ${page.text}")
            assertTrue("name=\"scope\"" in page.html && "value=\"$scope\"" in page.html)
            assertTrue(instruction.trim() in page.text)
            assertTrue(Regex("<details id=\"proposal-1-edit\" open").containsMatchIn(page.html))
            assertFalse("refresh.js" in page.html)
            assertFalse("Not submitted" in page.text)
            assertTrue("Accept with edits" in page.lines.last { "Accept" in it })
        }
        assertEquals("409 먼저 할 제안을 아직 정하지 않았습니다. 그 제안부터 맡기거나 버립니다.", send("proposals/2/accept", "agent" to "other", "scope" to "b", "instruction" to "고친 지시").let {
            // 맡길 수 없는 제안이라 칸이 없다. 고친 것은 따로 보여 준다.
            assertTrue("Not submitted Scope: b\n고친 지시" in it.text, it.text)
            "${it.response.statusCode()} ${alert(it)}"
        })
        assertEquals(0, count("task"))
        assertEquals(2, count("analysis_proposal where decision is null"))
        assertTrue("refresh.js" in client.get("/ui/analyses/ana_1").html)

        // 화면을 연 뒤에 다른 곳에서 버렸다.
        post("proposals/1/discard")
        assertEquals("409 이미 버렸거나 다른 내용으로 맡긴 제안입니다.", send("proposals/1/accept", "scope" to "a", "instruction" to "고친 지시").let {
            assertTrue("Not submitted Scope: a\n고친 지시" in it.text, it.text)
            "${it.response.statusCode()} ${alert(it)}"
        })
        assertEquals(404, send("proposals/9/accept", "instruction" to "고친다").response.statusCode())
    }

    @Test
    @DisplayName("질문에 모두 답해야 제안을 맡길 수 있다. 고르거나 적은 답만 저장하고, 어긋난 답이 있으면 하나도 저장하지 않는다")
    fun answers() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1)
        (1..3).forEach { question("ana_1", it) }
        assertTrue("위의 질문에 모두 답하면 맡길 수 있습니다." in client.get("/ui/analyses/ana_1").lines)
        assertTrue("가 (recommended)" in client.get("/ui/analyses/ana_1").text)

        listOf(
            emptyList<Pair<String, String>>() to "400 답을 고르거나 적습니다.",
            listOf("option-1" to "1", "option-2" to "other", "text-2" to " ") to "400 Question 2: Other를 고르고 답을 적지 않았습니다.",
            listOf("option-1" to "1", "option-2" to "2", "text-2" to "적은 답") to "400 Question 2: 선택지를 고르고 Other에도 적었습니다. 하나만 남깁니다.",
            listOf("option-1" to "1", "text-2" to "가".repeat(501)) to "400 Question 2: 답은 500자까지 적습니다.",
            listOf("option-1" to "1", "option-2" to "9") to "400 Question 2: 없는 선택지입니다. 다시 고릅니다.",
        ).forEach { (fields, expected) ->
            val page: Page = send("answers", *fields.toTypedArray())
            assertEquals(expected, "${page.response.statusCode()} ${alert(page)}")
            assertEquals("1" in fields.filter { it.first == "option-1" }.map { it.second }, Regex("id=\"question-1-1\"[^>]*checked").containsMatchIn(page.html))
            fields.find { it.first == "text-2" }?.let { (_, text) -> assertTrue("name=\"text-2\" value=\"${text.trim()}\"" in page.html) }
            assertEquals(0, count("analysis_question where answer is not null"))
        }

        assertEquals("302 /ui/analyses/ana_1", post("answers", "option-1" to "2", "text-1" to "", "text-2" to "", "text-3" to " <i>이렇게</i> "))
        val page: Page = client.get("/ui/analyses/ana_1")
        assertEquals(listOf("Answer: 나 방금", "Answer: <i>이렇게</i> 방금"), page.lines.filter { it.contains("Answer: ") }.map { "Answer: " + it.substringAfter("Answer: ") })
        assertFalse("option-1" in page.html)
        assertTrue("option-2" in page.html)

        // 그사이 다른 곳에서 다르게 답한 질문은 조용히 버리지 않는다.
        assertEquals("409 이미 다르게 답한 질문이 있습니다. 답을 바꾸려면 제안의 Instructions를 고쳐서 맡깁니다.", send("answers", "option-1" to "1").let { "${it.response.statusCode()} ${alert(it)}" })
        assertEquals("302 /ui/analyses/ana_1", post("answers", "option-2" to "1"))
        assertEquals("302 /ui/analyses/ana_1#proposal-1", post("proposals/1/accept", "agent" to "other", "scope" to "", "instruction" to "고친다"))
        assertEquals("고친다\n\n사람이 정한 것:\n- 질문 1\n  답: 나\n- 질문 2\n  답: 가\n- 질문 3\n  답: <i>이렇게</i>", jdbcClient.sql("select instruction from task").query(String::class.java).single())
    }

    @Test
    @DisplayName("제안 없이 질문만 있으면 답을 적을 칸 대신 이슈에 적으라고 한다")
    fun asksOnIssue() {
        analysis("ana_1", 7, "SUCCEEDED", summary = "정해야 한다")
        question("ana_1", 1)
        val page: Page = client.get("/ui/analyses/ana_1")
        assertTrue("답에 따라 할 일이 달라져 제안을 내지 않았습니다. 이슈에 답을 적고 새로 분석합니다." in page.lines)
        assertTrue("맡길 제안이 없습니다. 이유는 요약에 있습니다." in page.lines)
        assertEquals(emptyList<String>(), buttons(page))
    }

    @Test
    @DisplayName("기다리는 이유를 보여 주고 취소한다. 끝난 분석을 취소하면 이유와 함께 돌아온다")
    fun cancels() {
        analysis("ana_1", 7, "QUEUED")
        val waiting: Page = client.get("/ui/analyses/ana_1")
        assertTrue("차례를 기다립니다." in waiting.lines)
        assertEquals(listOf("cancel"), buttons(waiting))
        assertEquals("302 /ui/analyses/ana_1", post("cancel"))
        assertEquals(emptyList<String>(), buttons(client.get("/ui/analyses/ana_1")))

        assertEquals("302 /ui/analyses/ana_1?error=ADE-026", post("cancel"))
        val rejected: Page = client.get("/ui/analyses/ana_1?error=ADE-026")
        assertEquals("이미 끝난 분석은 취소할 수 없습니다. Dismiss", alert(rejected))
        assertEquals(404, client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/analyses/none/cancel")).POST(HttpRequest.BodyPublishers.noBody())).response.statusCode())

        analysis("ana_2", 8, "RUNNING")
        assertTrue("이슈와 코드를 읽고 있습니다. 끝나면 여기에 제안이 보입니다." in client.get("/ui/analyses/ana_2").lines)
        post("cancel", id = "ana_2")
        val canceling: Page = client.get("/ui/analyses/ana_2")
        assertTrue("Canceling" in canceling.text)
        assertEquals(emptyList<String>(), buttons(canceling))
    }

    private fun analysis(id: String, issue: Int, status: String, minutesAgo: Int = 0, summary: String? = null, failure: String? = null) = jdbcClient.sql(
        "insert into analysis (id, repo, issue_number, agent_name, status, created_at, summary, failure_reason) values (?, 'octo/sample', ?, 'analyst', ?, utc_timestamp(6) - interval ? minute, ?, ?)",
    ).params(listOf(id, issue, status, minutesAgo, summary, failure)).update()

    private fun proposal(analysis: String, number: Int, scope: String? = null, instruction: String = "고친다", files: String = "[]", after: Int? = null) = jdbcClient.sql(
        "insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files, after_number) values (?, ?, ?, ?, '이유', ?, ?)",
    ).params(listOf(analysis, number, scope, instruction, files, after)).update()

    private fun question(analysis: String, number: Int) =
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, ?, ?, '[\"가\",\"나\"]', 1, '이유')").params(analysis, number, "질문 $number").update()

    private fun count(from: String): Int = jdbcClient.sql("select count(*) from $from").query(Int::class.java).single()

    private fun alert(page: Page): String = HtmlUtils.htmlUnescape(checkNotNull(Regex("<p class=\"alert\".*?</p>", RegexOption.DOT_MATCHES_ALL).find(page.html)) { "이유가 없습니다." }.value.replace(Regex("<[^>]*>"), " ").trim().replace(Regex(" +"), " "))

    private fun buttons(page: Page): List<String> = Regex("<button[^>]* id=\"([^\"]+)\"").findAll(page.html).map { it.groupValues[1] }.toList()

    private fun send(path: String, vararg fields: Pair<String, String>, id: String = "ana_1"): Page {
        val body: String = fields.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        return client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/analyses/$id/$path")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)))
    }

    private fun post(path: String, vararg fields: Pair<String, String>, id: String = "ana_1"): String =
        send(path, *fields, id = id).let { "${it.response.statusCode()} ${it.response.headers().firstValue("Location").orElse(it.text)}" }
}
