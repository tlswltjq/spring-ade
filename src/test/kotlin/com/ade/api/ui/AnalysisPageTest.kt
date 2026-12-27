package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.domain.AgentWork
import com.ade.domain.AnalysisStart
import com.ade.domain.WorkReadiness
import com.ade.testAgent
import com.ade.testAnalyst
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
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
    @DisplayName("분석을 새 것부터 보여 주고, 사람이 할 일을 적는다. 정할 것이 남은 것만 거를 수 있다")
    fun lists() {
        assertTrue("아직 분석한 이슈가 없습니다. 이슈에 /ade 분석 이라고 댓글을 쓰면 시작합니다." in client.get("/ui/analyses").lines)
        val none: Page = client.get("/ui/analyses?undecided=true")
        assertTrue("정할 것이 남은 분석이 없습니다." in none.text && "id=\"next-step\"" !in none.html, none.text)

        analysis("ana_1", 1, "SUCCEEDED", minutesAgo = 5, summary = "\n<b>첫 줄</b>\n둘째 줄")
        proposal("ana_1", 1)
        proposal("ana_1", 2)
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = utc_timestamp(6) where proposal_number = 1").update()
        question("ana_1", 1)
        analysis("ana_2", 2, "SUCCEEDED", minutesAgo = 4, summary = "이미 됐다")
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
                "octo/sample #2 이미 됐다 No proposals analyst 4분 전",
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
        // 정하는 사이에 줄어 없어진 쪽이다.
        val beyond: Page = client.get("/ui/analyses?undecided=true&page=9")
        assertTrue("이 페이지에는 분석이 없습니다." in beyond.text, beyond.text)
        assertEquals("/ui/analyses?undecided=true", beyond.href("next-step"))
        // 이력이 있으면 정할 것이 없을 때 모두 보는 길을 준다.
        jdbcClient.sql("update analysis_proposal set decision = 'DISCARDED', decided_at = utc_timestamp(6)").update()
        val decided: Page = client.get("/ui/analyses?undecided=true")
        assertTrue("정할 것이 남은 분석이 없습니다." in decided.text, decided.text)
        assertEquals("/ui/analyses", decided.href("next-step"))
    }

    @Test
    @DisplayName("프로젝트가 없는 서버에서는 프로젝트로 거를 수 없고, 빈 목록은 이슈의 댓글로 분석할 수 있는지와 고칠 곳을 알린다")
    fun explainsEmptyList() {
        assertEquals(listOf(404, 200), listOf("prj_none", "").map { client.get("/ui/analyses?project=$it").response.statusCode() })
        fun empty(link: String): String = client.get("/ui/analyses").let { "${it.lines.drop(2).joinToString(" ")} ${it.href("next-step")}" }.also { assertTrue(it.endsWith(link), it) }

        // 같은 DB를 쓰는 다른 테스트가 등록한 것이 남아 있으면 그것이 분석을 맡을 수 있다.
        jdbcClient.sql("delete from agent_version where executor = 'SPRING_AI'").update()
        listOf("analyst", "another").forEach { registerAgent.execute(testAnalyst(name = it)) }
        jdbcClient.sql("update agent_version set resources = '[\"gone\"]' where agent_name = 'analyst'").update()
        assertTrue("기본 분석 에이전트(analyst)가 쓸 자원이 없어 이슈의 /ade 분석 댓글로 시킨 것은 실행할 수 없습니다." in empty("Agents /ui/agents"))
        jdbcClient.sql("delete from agent_version where agent_name = 'analyst'").update()
        assertTrue("기본 분석 에이전트(analyst)를 등록하지 않아 이슈의 /ade 분석 댓글은 맡을 수 없습니다." in empty("New agent /ui/agents/new"))
        jdbcClient.sql("update agent_version set resources = '[\"gone\"]' where agent_name = 'another'").update()
        assertTrue("분석을 맡을 에이전트가 쓸 자원이 없습니다. 서버의 설정(ade.resources)에 적고" in empty("Agents /ui/agents"))
        jdbcClient.sql("delete from agent_version where agent_name = 'another'").update()
        assertTrue("분석을 맡을 수 있는 에이전트가 없습니다." in empty("New agent /ui/agents/new"))

        // 기본 분석 에이전트를 설정에 적지 않은 서버.
        val unset = EmptyAnalyses.of(AnalysisStart(WorkReadiness(AgentWork.ANALYSIS, null, listOf("another"), emptySet(), configured = null, isServerDefault = true), projects = null), project = null)
        assertEquals("기본 분석 에이전트를 정하지 않아 이슈의 /ade 분석 댓글은 맡을 수 없습니다. /ui/agents", "${unset.text} ${unset.link?.href}")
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

        assertEquals("302 /ui/analyses/ana_1", click(page, "proposal-1-discard"))
        val after: Page = client.get("/ui/analyses/ana_1")
        assertFalse("PR이 병합된 뒤에" in after.text)
        assertTrue("먼저 할 제안을 제외해 기다리지 않습니다. 맡기면 바로 시작합니다." in after.lines)
        assertEquals(listOf("proposal-2-accept", "proposal-2-discard"), buttons(after))
        assertEquals(404, client.get("/ui/analyses/none").response.statusCode())
    }

    @Test
    @DisplayName("정할 제안이 있으면 같은 이슈에 따로 맡긴 끝나지 않은 일을 알린다. 이 분석의 제안으로 만든 작업과 병합된 것은 빼고, 맡기는 것은 막지 않는다")
    fun showsOthers() {
        analysis("ana_1", 7, "SUCCEEDED")
        listOf("a", "b").forEachIndexed { index, scope -> proposal("ana_1", index + 1, scope = scope) }
        assertEquals("302 /ui/analyses/ana_1#proposal-1", post("proposals/1/accept", "agent" to "kotlin-backend", "scope" to "a", "instruction" to "고친다"))
        assertFalse("id=\"others\"" in client.get("/ui/analyses/ana_1").html)

        jdbcClient.sql("insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, created_at, updated_at) values ('tsk_open', 'octo/sample', 7, '', 'other', 'main', 'PR_OPENED', now(6), now(6)), ('tsk_old', 'octo/sample', 7, '', 'other', 'main', 'PR_OPENED', now(6), now(6)), ('tsk_c', 'octo/sample', 7, 'c', 'other', 'main', 'QUEUED', now(6), now(6))").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values ('tsk_open', 8, 'OPEN', 0, now(6), null), ('tsk_old', 6, 'MERGED', 0, now(6), now(6))").update()
        val page: Page = client.get("/ui/analyses/ana_1")
        assertTrue(page.lines.any { it.startsWith("이 이슈에 따로 맡긴 일이 있습니다:") && "PR #8" in it && "작업 c" in it && "#6" !in it }, page.text)
        assertEquals("https://github.com/octo/sample/pull/8", page.href("other-tsk_open"))
        assertEquals("302 /ui/analyses/ana_1#proposal-2", post("proposals/2/accept", "agent" to "kotlin-backend", "scope" to "b", "instruction" to "고친다"))
        assertFalse("id=\"others\"" in client.get("/ui/analyses/ana_1").html)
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
            Triple("other", "a", "가".repeat(4001)) to "400 Instructions는 뒤에 붙는 질문과 답까지 합쳐 4000자까지입니다. 1자를 줄여서 다시 맡깁니다.",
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
        click(client.get("/ui/analyses/ana_1"), "proposal-1-discard")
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
            listOf("option-1" to "1", "option-2" to "2", "text-2" to "가".repeat(493)) to "400 Question 2: 답은 고른 선택지까지 합쳐 500자까지 적습니다. 2자를 줄입니다.",
            listOf("option-1" to "1", "text-2" to "가".repeat(501)) to "400 Question 2: 답은 500자까지 적습니다. 1자를 줄입니다.",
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
    @DisplayName("선택지를 고르고 적은 것은 조건으로 덧붙어, 맡길 때 둘 다 지시에 붙는다. 칸에 그렇다고 적혀 있다")
    fun addsCondition() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1)
        (1..2).forEach { question("ana_1", it) }
        val page: Page = client.get("/ui/analyses/ana_1")
        assertTrue("선택지를 골랐으면 여기에 적은 것이 그 답에 조건으로 덧붙습니다. Other를 골랐거나 고르지 않았으면" in page.text, page.text)
        assertFalse("maxlength=\"500\"" in page.html || "maxlength=\"4000\"" in page.html)

        assertEquals("302 /ui/analyses/ana_1", post("answers", "option-1" to "1", "text-1" to " 관리자는 뺀다 ", "option-2" to "2", "text-2" to "가".repeat(491)))
        assertEquals(listOf("가\n덧붙인 말: 관리자는 뺀다", "나\n덧붙인 말: ${"가".repeat(491)}"), jdbcClient.sql("select answer from analysis_question order by question_number").query(String::class.java).list())
        assertEquals("302 /ui/analyses/ana_1#proposal-1", click(client.get("/ui/analyses/ana_1"), "proposal-1-accept"))
        assertEquals("고친다\n\n사람이 정한 것:\n- 질문 1\n  답: 가\n  덧붙인 말: 관리자는 뺀다\n- 질문 2\n  답: 나\n  덧붙인 말: ${"가".repeat(491)}", instruction())
    }

    @Test
    @DisplayName("고친 지시와 뒤에 붙는 글을 합쳐 4000자면 맡고, 4001자면 1자를 줄이라고 한다. 화면이 적은 상한과 같고, 줄바꿈은 한 글자로 센다")
    fun countsEditedInstruction() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1)
        question("ana_1", 1)
        post("answers", "option-1" to "2")
        val page: Page = client.get("/ui/analyses/ana_1")
        val appended = "\n\n사람이 앞서 정한 것. 위의 지시와 다르면 위의 지시를 따른다:\n- 질문 1\n  답: 나"
        val left: Int = 4000 - appended.length
        assertTrue(" ${left}자까지. 뒤에 붙는 질문과 답까지 합쳐 4000자를 넘을 수 없습니다." in page.text, page.text)
        // 고치지 않았을 때 붙는 글이다.
        assertTrue("<pre class=\"prose\" id=\"proposal-1-answers-text\">사람이 정한 것:\n- 질문 1\n  답: 나</pre>" in page.html, page.html)
        assertFalse(Regex("<details id=\"proposal-1-edit\" open").containsMatchIn(page.html))

        val form = PageForm(page, "proposal-1-accept")
        val long: Page = client.send(form.request(port, "instruction" to "첫 줄\r\n" + "가".repeat(left - 3)))
        assertEquals("400 Instructions는 뒤에 붙는 질문과 답까지 합쳐 4000자까지입니다. 1자를 줄여서 다시 맡깁니다.", "${long.response.statusCode()} ${alert(long)}")
        assertEquals("첫 줄\n" + "가".repeat(left - 3), PageForm(long, "proposal-1-accept").fields["instruction"]?.replace("\r\n", "\n"))
        assertTrue("사람이 앞서 정한 것. 위의 지시와 다르면 위의 지시를 따른다: - 질문 1 답: 나" in long.lines, long.text)
        assertEquals(0, count("task"))

        assertEquals("302 /ui/analyses/ana_1#proposal-1", client.send(form.request(port, "instruction" to "첫 줄\r\n" + "가".repeat(left - 4) + "\r\n")).response.let { "${it.statusCode()} ${it.headers().firstValue("Location").orElse(null)}" })
        assertEquals("첫 줄\n" + "가".repeat(left - 4) + appended, instruction())
        assertEquals(4000, instruction().length)
    }

    @Test
    @DisplayName("고치지 않은 제안도 붙는 글까지 4000자면 맡는다. 넘치면 맡기기 전에 알리고 고치는 칸을 펼친다. 고치면 붙는 글이 길어지는 만큼까지 줄이라고 한다")
    fun countsProposedInstruction() {
        val proposed = "\n\n사람이 정한 것:\n- 질문 1\n  답: 나"
        val edited = "\n\n사람이 앞서 정한 것. 위의 지시와 다르면 위의 지시를 따른다:\n- 질문 1\n  답: 나"
        val fits: Int = 4000 - proposed.length
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1, scope = "a", instruction = "가".repeat(fits))
        proposal("ana_1", 2, scope = "b", instruction = "나".repeat(fits + 1))
        question("ana_1", 1)
        post("answers", "option-1" to "2")

        val page: Page = client.get("/ui/analyses/ana_1")
        val excess: Int = fits + 1 + edited.length - 4000
        assertEquals(listOf("질문과 답을 뒤에 붙이면 4000자를 넘습니다. Instructions에서 ${excess}자를 줄여야 맡길 수 있습니다."), page.lines.filter { it.startsWith("질문과 답을 뒤에") })
        assertEquals(listOf(false, true), (1..2).map { Regex("<details id=\"proposal-$it-edit\" open").containsMatchIn(page.html) })

        assertEquals("302 /ui/analyses/ana_1#proposal-1", click(page, "proposal-1-accept"))
        assertEquals(4000, instruction().length)
        assertEquals("ACCEPTED", jdbcClient.sql("select decision from analysis_proposal where proposal_number = 1").query(String::class.java).single())
        val rejected: Page = client.send(PageForm(page, "proposal-2-accept").request(port))
        assertEquals("Instructions는 뒤에 붙는 질문과 답까지 합쳐 4000자까지입니다. ${excess}자를 줄여서 다시 맡깁니다.", alert(rejected))
        // 고친 뒤에도 넘치면 고친 것으로 센다. 두 곳이 같은 수를 말한다.
        client.send(PageForm(page, "proposal-2-accept").request(port, "instruction" to "나".repeat(fits + 6 - excess))).let {
            assertTrue("5자를 줄여서" in alert(it), alert(it))
            assertEquals(1, it.lines.count { line -> "Instructions에서 5자를 줄여야" in line }, it.text)
        }
        // 알려 준 만큼 줄이면 꼭 맞는다.
        assertEquals(400, client.send(PageForm(page, "proposal-2-accept").request(port, "instruction" to "나".repeat(fits + 2 - excess))).response.statusCode())
        assertEquals(302, client.send(PageForm(page, "proposal-2-accept").request(port, "instruction" to "나".repeat(fits + 1 - excess))).response.statusCode())
        assertEquals(listOf(4000, 4000), jdbcClient.sql("select char_length(instruction) from task").query(Int::class.java).list())
    }

    @Test
    @DisplayName("뒤의 제안이 기다리는 제안을 버리려 하면, 가운데를 버린 것까지 건너 무엇을 기다리게 되는지 먼저 보여 준다. 버려도 작업은 생기지 않는다")
    fun tellsDiscardEffect() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1, scope = "a")
        proposal("ana_1", 2, scope = "b", after = 1)
        proposal("ana_1", 3, scope = "c", after = 2)
        proposal("ana_1", 4, scope = "d", after = 2)
        val page: Page = client.get("/ui/analyses/ana_1")
        assertEquals(listOf("Proposal 2는 기다릴 것이 없어져, 맡기면 바로 시작합니다."), effect(page, 1))
        assertEquals(listOf("Proposal 3은 Proposal 1의 PR을 기다립니다.", "Proposal 4는 Proposal 1의 PR을 기다립니다."), effect(page, 2))
        assertTrue("제외해도 저절로 시작하는 작업은 없습니다. 제외한 제안은 되돌릴 수 없습니다." in page.lines)
        // 기다리는 제안이 없으면 한 번에 버린다.
        assertEquals(emptyList<String>(), effect(page, 3))

        assertEquals("302 /ui/analyses/ana_1", click(page, "proposal-2-discard"))
        val after: Page = client.get("/ui/analyses/ana_1")
        assertEquals(listOf("Proposal 3은 기다릴 것이 없어져, 맡기면 바로 시작합니다.", "Proposal 4는 기다릴 것이 없어져, 맡기면 바로 시작합니다."), effect(after, 1))
        assertEquals(2, after.lines.count { it == "Proposal 1의 PR이 병합된 뒤에 시작합니다." })
        assertEquals("302 /ui/analyses/ana_1", click(after, "proposal-1-discard"))
        assertEquals(2, client.get("/ui/analyses/ana_1").lines.count { it == "먼저 할 제안을 제외해 기다리지 않습니다. 맡기면 바로 시작합니다." })
        assertEquals(0, count("task"))
    }

    @Test
    @DisplayName("대신 기다릴 제안을 이미 맡겼으면 그 PR이 끝났을 수 있다고 말한다")
    fun tellsAcceptedPrior() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1, scope = "a")
        proposal("ana_1", 2, scope = "b", after = 1)
        proposal("ana_1", 3, scope = "c", after = 2)
        assertEquals("302 /ui/analyses/ana_1#proposal-1", click(client.get("/ui/analyses/ana_1"), "proposal-1-accept"))
        val page: Page = client.get("/ui/analyses/ana_1")
        assertEquals(listOf("Proposal 3은 이미 맡긴 Proposal 1의 PR이 병합되기를 기다립니다. 벌써 병합됐으면 맡기는 대로 시작하고, 그 작업이 실패했거나 취소됐거나 PR이 닫혔으면 시작하지 않습니다."), effect(page, 2))
        click(page, "proposal-2-discard")
        assertEquals("302 /ui/analyses/ana_1#proposal-3", click(client.get("/ui/analyses/ana_1"), "proposal-3-accept"))
        assertEquals(listOf("a null", "c a"), jdbcClient.sql("select concat(t.scope, ' ', ifnull(p.scope, 'null')) from task t left join task p on p.id = t.after_task_id order by t.scope").query(String::class.java).list())
    }

    @Test
    @DisplayName("보여 준 뒤에 다른 제안을 정해 순서가 달라졌으면 버리지 않고, 달라진 것을 펼쳐 다시 보여 준다. 확인 없이 온 것도 버리지 않는다")
    fun rechecksDiscard() {
        analysis("ana_1", 7, "SUCCEEDED")
        proposal("ana_1", 1, scope = "a")
        proposal("ana_1", 2, scope = "b", after = 1)
        proposal("ana_1", 3, scope = "c", after = 2)
        val old: Page = client.get("/ui/analyses/ana_1")
        click(old, "proposal-1-discard")

        val again: Page = client.send(PageForm(old, "proposal-2-discard").request(port))
        assertEquals("409 그사이 다른 제안을 정해, 제외하면 달라지는 순서가 바뀌었습니다. 아직 제외하지 않았습니다. 다시 확인해 주세요.", "${again.response.statusCode()} ${alert(again)}")
        assertEquals(listOf("Proposal 3은 기다릴 것이 없어져, 맡기면 바로 시작합니다."), effect(again, 2))
        assertTrue(Regex("<details id=\"proposal-2-discard-check\" open").containsMatchIn(again.html))
        assertFalse("refresh.js" in again.html)
        assertEquals(409, send("proposals/2/discard").response.statusCode())
        assertEquals(400, send("proposals/2/discard", "followers" to "x").response.statusCode())
        assertEquals(2, count("analysis_proposal where decision is null"))

        assertEquals("302 /ui/analyses/ana_1", click(again, "proposal-2-discard"))
        // 이미 버린 것을 다시 버리면 그대로다. 앞의 화면이 보여 준 순서와 달라도 바뀔 것이 없다.
        assertEquals("302 /ui/analyses/ana_1", click(old, "proposal-2-discard"))
        assertEquals("302 /ui/analyses/ana_1#proposal-3", click(client.get("/ui/analyses/ana_1"), "proposal-3-accept"))
        assertEquals("302 /ui/analyses/ana_1?error=ADE-025", click(old, "proposal-3-discard"))
        assertEquals(404, send("proposals/9/discard").response.statusCode())
    }

    @Test
    @DisplayName("이어진 제안 둘을 함께 버려도, 본 것과 다르게 버리는 일은 없다")
    fun discardsOneByOne() {
        // 겹치는 때가 매번 같지 않아 되풀이한다.
        repeat(20) {
            clean()
            analysis("ana_1", 7, "SUCCEEDED")
            proposal("ana_1", 1, scope = "a")
            proposal("ana_1", 2, scope = "b", after = 1)
            proposal("ana_1", 3, scope = "c", after = 2)
            val page: Page = client.get("/ui/analyses/ana_1")
            val start = CyclicBarrier(2)
            val answers: List<Int> = Executors.newFixedThreadPool(2).use { pool ->
                listOf("proposal-1-discard", "proposal-2-discard").map { button -> pool.submit<Int> { start.await(); client.send(PageForm(page, button).request(port)).response.statusCode() } }.map { it.get() }
            }
            // 1번은 2번이 기다린다고, 2번은 3번이 1번을 기다리게 된다고 보여 주었다. 먼저 버린 것이 뒤의 것을 달라지게 한다.
            assertEquals(listOf(302, 409), answers.sorted())
            assertEquals(2, count("analysis_proposal where decision is null"))
        }
    }

    @Test
    @DisplayName("제안 없이 질문만 냈으면 할 일이다. 모두 답하면 저장하고 이어서 분석한다. 두 번 눌러도 분석은 하나다")
    fun answersAndContinues() {
        asking("ana_1", 7, questions = 2)
        assertEquals(listOf("octo/sample #7 정해야 한다 답할 질문 2개. 답하면 이어서 분석합니다. 답변 필요 analyst 방금"), undecided())
        val page: Page = client.get("/ui/analyses/ana_1")
        assertEquals(listOf("dismiss", "continue"), buttons(page))
        assertTrue("답하고 분석" in page.lines && "/ade 분석" in page.text, page.text)
        assertTrue("덧붙일 조건이나 다른 답" in page.text && "적은 것이 그 답에 조건으로 덧붙습니다." in page.text, page.text)
        assertFalse("아래의 제안을 맡길 때" in page.text)

        listOf(
            emptyList<Pair<String, String>>() to "400 Question 1: 답을 고르거나 적습니다. 모두 답해야 이어서 분석합니다.",
            listOf("option-1" to "2", "text-2" to " ") to "400 Question 2: 답을 고르거나 적습니다. 모두 답해야 이어서 분석합니다.",
            listOf("text-2" to "가".repeat(501)) to "400 Question 2: 답은 500자까지 적습니다. 1자를 줄입니다.",
            listOf("option-1" to "2", "text-1" to "가".repeat(500), "option-2" to "1") to "400 Question 1: 답은 고른 선택지까지 합쳐 500자까지 적습니다. 9자를 줄입니다.",
        ).forEach { (fields, expected) ->
            val rejected: Page = send("answers", *fields.toTypedArray())
            assertEquals(expected, "${rejected.response.statusCode()} ${alert(rejected)}")
            assertFalse("refresh.js" in rejected.html)
            assertEquals("option-1" in fields.map { it.first }, Regex("id=\"question-1-2\"[^>]*checked").containsMatchIn(rejected.html))
        }
        assertEquals(0, count("analysis_question where answer is not null"))

        val answers: Array<Pair<String, String>> = arrayOf("option-1" to "2", "text-1" to "관리자는 뺀다", "option-2" to "other", "text-2" to "가".repeat(500))
        val next: String = post("answers", *answers)
        assertTrue(Regex("302 /ui/analyses/ana_[0-9a-f]{32}").matches(next), next)
        assertEquals(next, post("answers", *answers))
        assertEquals("analyst 7 QUEUED", jdbcClient.sql("select concat_ws(' ', agent_name, issue_number, status) from analysis where id <> 'ana_1'").query(String::class.java).single())
        assertEquals(listOf("나\n덧붙인 말: 관리자는 뺀다", "가".repeat(500)), jdbcClient.sql("select answer from analysis_question order by question_number").query(String::class.java).list())
        // 다른 tab에서 다르게 답했다. 먼저 저장한 답이 남고, 이어진 분석을 알려 준다.
        val other: Page = send("answers", "option-1" to "1", "option-2" to "1")
        assertEquals("409 그사이 다르게 답한 질문이 있어 이번 답은 받지 않았습니다. 먼저 저장한 답을 따릅니다.", "${other.response.statusCode()} ${alert(other)}")
        assertTrue("받지 않은 답: 가" in other.text, other.text)
        assertEquals(next.substringAfter(' '), other.href("next-work"))
        assertEquals(emptyList<String>(), buttons(other))
        assertTrue("대체됨" in other.text)
        assertEquals(emptyList<String>(), undecided())
    }

    @Test
    @DisplayName("답은 저장했는데 분석을 맡기지 못하면 답이 남고 다시 분석할 수 있다. 앞의 에이전트가 분석을 맡지 못하게 됐으면 기본 분석 에이전트를 찾는다")
    fun keepsAnswersWhenNotSubmitted() {
        asking("ana_1", 7)
        jdbcClient.sql("update analysis set repo = 'octo/gone'").update()
        val rejected: Page = send("answers", "option-1" to "1")
        assertEquals("422 지금은 이 저장소의 분석을 맡길 수 없습니다. 멈췄거나 막힌 프로젝트면 다시 시작한 뒤 누릅니다.", "${rejected.response.statusCode()} ${alert(rejected)}")
        assertTrue("Answer: 가" in rejected.text && "다시 분석" in rejected.lines && "답은 모두 저장했습니다." in rejected.text, rejected.text)
        assertFalse("data-unsent" in rejected.html || "option-1" in rejected.html)
        assertEquals(1, undecided("octo/gone").size)

        jdbcClient.sql("update analysis set repo = 'octo/sample'").update()
        jdbcClient.sql("update agent_version set executor = 'CLAUDE_CLI' where agent_name = 'analyst'").update()
        val noAgent: Page = send("answers")
        assertEquals("422 분석을 맡을 에이전트가 없습니다. Agents에서 등록한 뒤 다시 누릅니다.", "${noAgent.response.statusCode()} ${alert(noAgent)}")
        jdbcClient.sql("update agent_version set executor = 'SPRING_AI' where agent_name = 'analyst'").update()
        assertEquals(listOf("octo/sample #7 정해야 한다 답은 적었지만 아직 다시 분석하지 않았습니다. 답변 필요 analyst 방금"), undecided())

        assertTrue(post("answers").startsWith("302 /ui/analyses/ana_"))
        assertEquals(emptyList<String>(), undecided())
    }

    @Test
    @DisplayName("같은 이슈의 새 분석이 돌거나 성공하면 할 일에서 빠지고, 실패하거나 취소하면 다시 나온다. 끝난 뒤에 작업으로 맡겨도 빠진다")
    fun waitsUntilFollowed() {
        asking("ana_1", 7, minutesAgo = 10)
        analysis("ana_other", 8, "SUCCEEDED")
        analysis("ana_old", 7, "SUCCEEDED", minutesAgo = 20)
        assertEquals(1, undecided().size)
        analysis("ana_2", 7, "QUEUED", minutesAgo = 5)
        mapOf("QUEUED" to 0, "RUNNING" to 0, "FAILED" to 1, "CANCELED" to 1, "INTERRUPTED" to 1, "SUCCEEDED" to 0).forEach { (status, count) ->
            jdbcClient.sql("update analysis set status = ? where id = 'ana_2'").param(status).update()
            assertEquals(count, undecided().size, status)
            assertEquals(count > 0, "id=\"continue\"" in client.get("/ui/analyses/ana_1").html, status)
        }
        assertEquals("/ui/analyses/ana_2", client.get("/ui/analyses/ana_1").href("next-work"))
        assertTrue("octo/sample #7 정해야 한다 대체됨 analyst 10분 전" in client.get("/ui/analyses").lines)
        // 열어 둔 화면에서 뒤늦게 답했다. 답은 남기지만, 이미 끝난 분석에 넘긴 것처럼 보이지 않게 한다.
        jdbcClient.sql("update analysis set started_at = created_at where id = 'ana_2'").update()
        val late: Page = send("answers", "option-1" to "1")
        assertEquals("409 그사이 같은 이슈를 새로 분석했거나 작업으로 맡겼습니다. 이미 시작한 일에는 이 답이 전해지지 않습니다.", "${late.response.statusCode()} ${alert(late)}")
        assertEquals("302 /ui/analyses/ana_1?error=ADE-087", post("dismiss"))
        assertTrue("답을 기다리는 분석이 아닙니다." in alert(client.get("/ui/analyses/ana_1?error=ADE-087")))

        // 분석하기 전에 맡긴 작업은 이것을 이은 것이 아니다.
        jdbcClient.sql("update analysis set status = 'FAILED' where id = 'ana_2'").update()
        task("tsk_1", 7, minutesAgo = 11)
        task("tsk_2", 8, minutesAgo = 1)
        assertEquals(1, undecided().size)
        task("tsk_3", 7, minutesAgo = 1)
        assertEquals(emptyList<String>(), undecided())
        assertEquals("/ui/tasks/tsk_3", client.get("/ui/analyses/ana_1").href("next-work"))
        assertEquals(409, send("answers", "option-1" to "1").response.statusCode())
        // 질문도 제안도 없는 분석은 할 일이 아니다.
        assertFalse("id=\"continue\"" in client.get("/ui/analyses/ana_other").html)
        assertEquals("302 /ui/analyses/ana_other?error=ADE-087", post("dismiss", id = "ana_other"))
        assertEquals(404, send("dismiss", id = "none").response.statusCode())
    }

    @Test
    @DisplayName("답하지 않기로 하면 할 일에서 빠지고 기록은 남는다. 그 화면에서 답하고 이어서 분석하면 거둔 것이다")
    fun dismisses() {
        asking("ana_1", 7)
        assertEquals("302 /ui/analyses/ana_1", post("dismiss"))
        val first: String? = dismissedAt()
        assertEquals("302 /ui/inbox", post("dismiss", "back" to "/ui/inbox"))
        assertEquals("302 /ui/analyses/ana_1", post("dismiss", "back" to "https://evil.example/ui/"))
        assertEquals(first, checkNotNull(dismissedAt()))
        assertEquals(emptyList<String>(), undecided())
        val page: Page = client.get("/ui/analyses/ana_1")
        assertEquals(listOf("continue"), buttons(page))
        assertTrue("그만둠" in page.text && "답하지 않기로 한 분석입니다." in page.text, page.text)
        assertTrue("octo/sample #7 정해야 한다 그만둠 analyst 방금" in client.get("/ui/analyses").lines)

        assertTrue(post("answers", "option-1" to "1").startsWith("302 /ui/analyses/ana_"))
        assertEquals(null, dismissedAt())
        jdbcClient.sql("update analysis set status = 'FAILED' where id <> 'ana_1'").update()
        assertEquals(1, undecided().size)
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
        assertEquals("이미 끝난 분석은 취소할 수 없습니다. 닫기", alert(rejected))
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

    // 제안 없이 질문만 낸 분석.
    private fun asking(id: String, issue: Int, questions: Int = 1, minutesAgo: Int = 0) {
        analysis(id, issue, "SUCCEEDED", minutesAgo, summary = "정해야 한다")
        jdbcClient.sql("update analysis set asks_only = true, finished_at = created_at where id = ?").param(id).update()
        (1..questions).forEach { question(id, it) }
    }

    private fun task(id: String, issue: Int, minutesAgo: Int) = jdbcClient.sql(
        "insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'main', 'CANCELED', utc_timestamp(6) - interval ? minute, utc_timestamp(6))",
    ).params(id, issue, minutesAgo).update()

    // 목록에서 정할 것이 남은 것만 거른 줄. 센 수와 메뉴의 할 일의 수도 같아야 한다.
    private fun undecided(repo: String = "octo/sample"): List<String> {
        val page: Page = client.get("/ui/analyses?undecided=true")
        val rows: List<String> = page.lines.filter { "$repo #" in it }
        assertTrue("All Needs decision ${rows.size}" in page.lines, page.text)
        assertEquals(if (rows.isEmpty()) "Inbox" else "Inbox ${rows.size}", page.menu.map { it.first }.single { it.startsWith("Inbox") })
        return rows
    }

    private fun dismissedAt(): String? = jdbcClient.sql("select dismissed_at from analysis where id = 'ana_1'").query(String::class.java).optional().orElse(null)

    private fun proposal(analysis: String, number: Int, scope: String? = null, instruction: String = "고친다", files: String = "[]", after: Int? = null) = jdbcClient.sql(
        "insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files, after_number) values (?, ?, ?, ?, '이유', ?, ?)",
    ).params(listOf(analysis, number, scope, instruction, files, after)).update()

    private fun question(analysis: String, number: Int) =
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, ?, ?, '[\"가\",\"나\"]', 1, '이유')").params(analysis, number, "질문 $number").update()

    private fun instruction(): String = jdbcClient.sql("select instruction from task").query(String::class.java).single()

    // 화면의 버튼을 그대로 누른다.
    private fun click(page: Page, button: String): String = client.send(PageForm(page, button).request(port)).response.let { "${it.statusCode()} ${it.headers().firstValue("Location").orElse(null)}" }

    // 그 제안을 버리면 달라진다고 보여 주는 것.
    private fun effect(page: Page, number: Int): List<String> =
        Regex("<ul[^>]* id=\"proposal-$number-discard-effect\">(.*?)</ul>", RegexOption.DOT_MATCHES_ALL).find(page.html)?.let { list -> Regex("<li>(.*?)</li>").findAll(list.value).map { it.groupValues[1] }.toList() }.orEmpty()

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
