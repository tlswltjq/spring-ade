package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.application.GetAgents
import com.ade.application.RegisterAgent
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.ResourceSelection
import com.ade.domain.SelectionMode
import com.ade.testAgent
import com.ade.testAnalyst
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.time.Duration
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

// 에이전트와 자원의 화면, 에이전트를 등록하고 고치는 화면. 자원은 테스트의 application.yml에 있다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val getAgents: GetAgents,
) {
    private val client = PageClient(port)

    // 실행기는 바꿀 수 없으므로, 같은 DB를 쓰는 다른 테스트를 위해 끝난 뒤에도 지운다.
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("에이전트의 마지막 버전과, 자원마다 실행 중인 수와 예산과 한도를 보여 준다. 인증 정보는 없다")
    fun showsAgentsAndResources() {
        assertTrue("기본 에이전트(kotlin-backend)를 아직 등록하지 않아" in client.get("/ui/agents").text)

        registerAgent.execute(testAgent(model = "old", resource = "claude-main"))
        registerAgent.execute(testAgent(resource = "claude-main", role = "<b>역할</b>"))
        registerAgent.execute(testAgent(name = "spare", selection = ResourceSelection(SelectionMode.ORDERED, listOf("claude-main", "anthropic-key")), fallback = "kotlin-backend"))
        jdbcClient.sql("insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, created_at, updated_at) values ('tsk_1', 'octo/sample', 1, '', 'spare', 'develop', 'RUNNING', utc_timestamp(6), utc_timestamp(6))").update()
        attempt("att_1", 1, "claude-main", "SUCCEEDED")
        attempt("att_2", 2, "anthropic-key", "SUCCEEDED", charged = "60")
        attempt("att_3", 3, "anthropic-key", "RUNNING", reserved = "5")
        jdbcClient.sql(
            "insert into task_attempt_quota values ('att_1', 'five_hour', 0.10, 0.31, 'allowed', utc_timestamp(6) + interval 150 minute, 'claude-main', utc_timestamp(6)), " +
                "('att_1', 'seven_day', 0.90, 0.99, 'allowed', utc_timestamp(6) + interval 50 hour, 'claude-main', utc_timestamp(6))",
        ).update()

        val page: Page = client.get("/ui/agents")

        assertEquals(200, page.response.statusCode())
        assertEquals(listOf("kotlin-backend", "spare"), page.lines.filter { it == "kotlin-backend" || it == "spare" })
        assertTrue("<b>역할</b>" in page.lines)
        assertTrue("Model some-model" in page.lines)
        assertTrue("Version v2 , 방금" in page.lines)
        assertTrue("Resource claude-main → anthropic-key Fallback: kotlin-backend" in page.lines, page.text)
        assertFalse("기본 에이전트(kotlin-backend)를 아직 등록하지 않아" in page.text)
        assertTrue("분석을 맡을 에이전트(analyst)를 아직 등록하지 않아" in page.text)
        registerAgent.execute(testAnalyst())
        with(client.get("/ui/agents")) {
            assertFalse("아직 등록하지 않아" in text)
            assertTrue("analyst Analysis default Edit" in text.replace('\n', ' '), text)
        }

        assertEquals("5-hour limit 31% used / 2시간 뒤 초기화, 방금 읽음", meter(page, "5-hour"))
        assertEquals("7-day limit 99% used / 90%를 넘어 초기화를 기다림, 2일 뒤 초기화, 방금 읽음", meter(page, "7-day"))
        assertEquals("Budget $100.00 $60.00 used / 실행 중인 일이 $5.00을 잡아 둠. $35.00 남음", meter(page, "Budget $100"))
        assertTrue("Running 1 / 5" in page.lines)
        assertTrue("Expires 2100-12-31" in page.lines)
        // 두 한도 가운데 늦게 초기화되는 것을 기다린다(ResourceChooser).
        assertTrue("한도를 거의 다 써 초기화를 기다립니다. 2일 뒤에 다시 봅니다." in page.lines)

        // 남은 예산이 35달러면 한 번에 상한의 1.2배인 36달러를 잡지 못한다.
        registerAgent.execute(testAgent(name = "big", resource = "anthropic-key", budgetUsd = BigDecimal(30)))
        assertEquals("Budget $100.00 $60.00 used / 실행 중인 일이 $5.00을 잡아 둠. $35.00 남음. 한 번에 금액 상한의 1.2배를 잡으므로 지금 시작하지 못하는 에이전트: big", meter(client.get("/ui/agents"), "Budget $100"))
        listOf("test-credential", "test-api-key").forEach { assertFalse(it in page.html) }
    }

    @Test
    @DisplayName("등록하면 비운 값은 API와 같은 기본값이 된다. 고치는 화면에는 지금의 값이 채워져 있고, 그대로 저장하면 버전이 늘지 않는다")
    fun registersAndEdits() {
        assertEquals("302 /ui/agents", describe(post("/ui/agents/new", "name" to "backend", "executor" to "CLAUDE_CLI", "timeLimitMinutes" to "3e1", "model" to " m1 ", "selection" to "FIXED", "resources" to "claude-main\r\n", "role" to "")))
        val first: AgentProfile = getAgents.execute().single().profile
        assertEquals("backend m1 null 30 5 [claude-main] null 21", with(first) { "$name $model $role ${timeLimit.toMinutes()} ${budgetUsd.toInt()} ${selection.resources} $fallback ${allowedTools.size}" })

        registerAgent.execute(testAgent(name = "other", resource = "claude-main"))
        val full = AgentProfile(
            "backend", AgentExecutor.CLAUDE_CLI, "m2", "\n첫 줄\r\n<둘째> \"줄\"\n", listOf("Edit", "Bash(./gradlew *)"),
            ResourceSelection(SelectionMode.ORDERED, listOf("anthropic-key", "claude-main")), Duration.ofMinutes(7), BigDecimal("1.50"), "other",
        )
        registerAgent.execute(full)
        val edit: Page = client.get("/ui/agents/backend/edit")
        assertEquals("302 /ui/agents", describe(post("/ui/agents/backend/edit", *fields(edit))))
        assertEquals(2, latest("backend").version)

        val changed: Array<Pair<String, String>> = fields(edit).map { (name, value) -> name to if (name == "model") "m3" else value }.toTypedArray()
        assertEquals("302 /ui/agents", describe(post("/ui/agents/backend/edit", *changed)))
        assertEquals(3, latest("backend").version)
        assertTrue(latest("backend").profile.hasSameContent(full.copy(model = "m3")))
    }

    @Test
    @DisplayName("거절되면 적은 값이 남은 채 이유가 보이고, 저장하지 않는다")
    fun keepsInputWhenRejected() {
        registerAgent.execute(testAgent(name = "backend", resource = "claude-main"))
        val input: Array<Pair<String, String>> = arrayOf("executor" to "CLAUDE_CLI", "model" to "m9", "role" to "<b>적은 역할</b>", "selection" to "FIXED")
        listOf(
            arrayOf("name" to "backend", "resources" to "claude-main") to "400 이미 있는 이름입니다.",
            arrayOf("name" to "new", "resources" to "none") to "422 등록하지 않은 자원",
            arrayOf("name" to "new", "resources" to "claude-main", "timeLimitMinutes" to "열") to "400 Timeout은 분 단위의 정수로 적습니다.",
            arrayOf("name" to "New", "resources" to "claude-main") to "400 에이전트의 이름이 올바르지 않습니다.",
            arrayOf("name" to "new", "resources" to "") to "400 고정이면 자원을 하나만 적습니다.",
            arrayOf("name" to "new", "resources" to "claude-main", "allowedTools" to "git status") to "400 허용할 도구가 올바르지 않습니다.",
            arrayOf("name" to "new", "resources" to "anthropic-key", "budgetUsd" to "90") to "422 자원의 예산이 한 번 실행할 때 잡아 두는 금액(Budget의 1.2배)보다",
            arrayOf("name" to "new", "resources" to "claude-main", "selection" to "none") to "400 자원을 고르는 방식이",
        ).forEach { (values, expected) ->
            val page: Page = post("/ui/agents/new", *values, *input.filter { (name, _) -> values.none { it.first == name } }.toTypedArray())
            assertTrue("${page.response.statusCode()} ${page.lines[2]}".startsWith(expected), "$expected != ${page.response.statusCode()} ${page.lines.take(4)}")
            val fields: Map<String, String> = fields(page).toMap()
            values.filter { it.first != "selection" }.forEach { (name, value) -> assertEquals(value, fields[name]) }
            assertEquals("m9 <b>적은 역할</b>", "${fields["model"]} ${fields["role"]}")
        }
        // 채워 둔 모델을 두고 실행기만 바꿨다.
        val mismatched: Page = post("/ui/agents/new", "name" to "codex", "executor" to "CODEX_CLI", "model" to "claude-sonnet-5-6", "role" to "", "selection" to "AUTOMATIC")
        assertTrue(mismatched.response.statusCode() == 400 && "Codex에 맞는 모델을 적습니다." in mismatched.text, mismatched.text)
        assertEquals(listOf("backend 1"), getAgents.execute().map { "${it.profile.name} ${it.version}" })

        assertEquals(404, post("/ui/agents/none/edit", *input).response.statusCode())
        assertEquals(404, client.get("/ui/agents/none/edit").response.statusCode())
    }

    private fun latest(name: String) = getAgents.execute().single { it.profile.name == name }

    // 막대의 글과 그 아래의 설명.
    private fun meter(page: Page, start: String): String = page.lines.indexOfFirst { it.startsWith(start) }.let { "${page.lines[it]} / ${page.lines[it + 1]}" }

    private fun describe(page: Page): String = "${page.response.statusCode()} ${page.response.headers().firstValue("Location").orElse(page.text)}"

    // browser가 그 화면의 form으로 보낼 값.
    private fun fields(page: Page): Array<Pair<String, String>> {
        val inputs: Sequence<Pair<String, String>> = Regex("<input id=\"([A-Za-z]+)\"[^>]*>").findAll(page.html).map { it.groupValues[1] to it.value.substringAfter(" value=\"", "").substringBefore("\"") }
        val areas: Sequence<Pair<String, String>> = Regex("<textarea id=\"([A-Za-z]+)\"[^>]*>([^<]*)</textarea>").findAll(page.html).map { it.groupValues[1] to HtmlUtils.htmlUnescape(it.groupValues[2]).replace(Regex("\r\n?|\n"), "\r\n") }
        val selects: Sequence<Pair<String, String>> = Regex("<select id=\"([A-Za-z]+)\".*?</select>", RegexOption.DOT_MATCHES_ALL).findAll(page.html)
            .map { it.groupValues[1] to Regex("<option value=\"([^\"]*)\" selected").find(it.value)?.groupValues?.get(1).orEmpty() }
        return (inputs + areas + selects).map { (name, value) -> name to HtmlUtils.htmlUnescape(value) }.toList().toTypedArray()
    }

    private fun post(path: String, vararg fields: Pair<String, String>): Page {
        val body: String = fields.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        return client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(body)))
    }

    private fun attempt(id: String, number: Int, resource: String, status: String, reserved: String? = null, charged: String? = null) {
        jdbcClient.sql(
            """
            insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at, reserved_usd, charged_usd)
            values (:id, 'tsk_1', :number, :status, 'spare', 'CLAUDE_CLI', 'm1', :resource, if(:resource = 'claude-main', 'SUBSCRIPTION', 'API_KEY'), utc_timestamp(6) - interval 1 minute, if(:status = 'RUNNING', null, utc_timestamp(6)), :reserved, :charged)
            """,
        ).param("id", id).param("number", number).param("resource", resource).param("status", status).param("reserved", reserved ?: charged).param("charged", charged).update()
    }
}
