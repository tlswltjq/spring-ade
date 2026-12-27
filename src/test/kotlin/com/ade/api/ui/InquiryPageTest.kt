package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.testAgent
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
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

// 작업 상세와 질문 화면, API에서 답하기. 작업 tsk_1이 이슈 7을 하다가 물었다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InquiryPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val client = PageClient(port)
    private val id: String get() = jdbcClient.sql("select max(id) from inquiry").query(String::class.java).single()

    @BeforeEach
    fun ask() {
        clean()
        registerAgent.execute(testAgent(resource = "claude-main"))
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, created_at, updated_at) " +
                "values ('tsk_1', 'octo/sample', 7, '', 'kotlin-backend', 'develop', 'ASKED', utc_timestamp(6), utc_timestamp(6))",
        ).update()
        insertInquiry("지난 <b>토큰</b>을 어떻게 할까?", """["모두 버린다", "기한까지 둔다"]""")
    }

    @AfterEach
    fun clean() = listOf("inquiry", "reply", "task").forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("작업 상세에서 선택지를 골라 답하면 그 화면으로 돌아오고, 작업은 다시 기다린다. 모델의 글에 든 HTML은 글자로만 보인다")
    fun answersOnTask() {
        val page: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("Needs answer", page.lines[page.lines.indexOf("#7") + 1].substringBefore(" Cancel"))
        assertTrue("Q$id. 지난 <b>토큰</b>을 어떻게 할까?" in page.text, page.text)
        assertTrue("기한까지 둔다 (추천)" in page.text && "추천하는 이유: 끊기지 않는다" in page.text, page.text)
        assertFalse("<b>토큰" in page.html)

        assertEquals("302 /ui/tasks/tsk_1", send(PageForm(page, "inquiry-$id-send").request(port, "option" to "2")))
        val answered: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("답: 기한까지 둔다 방금", answered.line("답:"))
        assertFalse("inquiry-$id-send" in answered.html)
        assertEquals("QUEUED", status())
    }

    @Test
    @DisplayName("보낼 수 없는 답이면 적은 것을 두고 이유를 보여 준다. 고친 뒤 보내면 처음의 화면으로 돌아간다")
    fun keepsTyped() {
        val form = PageForm(client.get("/ui/tasks/tsk_1"), "inquiry-$id-send")
        assertEquals("답을 고르거나 적습니다.", reject(form.request(port), 400).line("답을 고르거나"))
        reject(form.request(port, "option" to "other"), 400).line("다른 답을 고르고")
        reject(form.request(port, "option" to "9"), 400).line("그 번호의 선택지가")
        reject(form.request(port, "option" to "x"), 400).line("없는 선택지입니다")
        reject(form.request(port, "option" to "other", "text" to "가".repeat(2001)), 400).line("답은 2000자까지")
        val both: Page = reject(form.request(port, "option" to "1", "text" to "일주일만 </textarea> 둔다"), 400)
        both.line("선택지를 고르고 다른 답도")
        assertEquals("ASKED", status())
        assertFalse("refresh.js" in both.html)

        val again = PageForm(both, "inquiry-$id-send")
        assertEquals("1 일주일만 </textarea> 둔다", "${again.fields["option"]} ${again.fields["text"]}")
        assertEquals("302 /ui/tasks/tsk_1", send(again.request(port, "option" to "other")))
        assertEquals("일주일만 </textarea> 둔다", answer())
    }

    @Test
    @DisplayName("화면을 연 뒤에 다른 곳에서 답했거나 취소했으면 이유와 지금의 답을 보여 준다. 없는 질문은 404다")
    fun explainsLateAnswer() {
        val form = PageForm(client.get("/ui/inquiries/$id"), "inquiry-$id-send")
        assertEquals("200", api("$id/answer", """{"text":"먼저 온 답"}""").substringBefore(' '))
        val late: Page = reject(form.request(port, "option" to "1"), 409)
        late.line("먼저 온 다른 답이")
        assertEquals("답: 먼저 온 답 방금", late.line("답:"))
        assertFalse("Unsent answer" in late.text)
        // 답하는 칸이 없어졌어도 적은 글은 남는다.
        val typed: Page = reject(form.request(port, "option" to "other", "text" to "늦게 <적은> 답"), 409)
        assertEquals("늦게 <적은> 답", typed.lines[typed.lines.indexOf("Unsent answer") + 1])

        insertInquiry("다시 묻는다", "[]")
        jdbcClient.sql("update inquiry set status = 'WITHDRAWN', closed_at = asked_at where id = $id").update()
        reject(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/inquiries/$id/answer?text=1")).POST(HttpRequest.BodyPublishers.noBody()), 409).line("물은 일이 끝나거나")
        client.get("/ui/inquiries/$id").line("일이 끝나거나 취소되어")
        assertEquals("404 질문이 없습니다.", client.get("/ui/inquiries/99999999").let { "${it.response.statusCode()} ${it.line("질문이")}" })
    }

    @Test
    @DisplayName("목록에서 연 작업에서 답하면 돌아갈 목록을 지킨다. 거절된 화면에서도 그 작업으로 돌아갈 수 있다")
    fun keepsListWhileAnswering() {
        val task = "/ui/tasks/tsk_1?back=%2Fui%2Ftasks%3Fstage%3DQUESTION%23tsk_1"
        val form = PageForm(client.get(task), "inquiry-$id-send")
        val rejected: Page = reject(form.request(port), 400)
        assertEquals(task, rejected.href("task"))
        assertEquals("302 $task", send(PageForm(rejected, "inquiry-$id-send").request(port, "option" to "1")))
    }

    @Test
    @DisplayName("답한 뒤에는 ADE의 화면으로만 돌아간다")
    fun returnsOnlyToOwnScreens() {
        listOf("https://evil.example/ui/", "//evil.example", "/ui/../logout%0d", "/ui/{x}", "/logout", "/ui/tasks\r\nX: 1").forEach { back ->
            clean()
            ask()
            assertEquals("302 /ui/inquiries/$id", send(PageForm(client.get("/ui/inquiries/$id"), "inquiry-$id-send").request(port, "option" to "1", "back" to back)), back)
        }
    }

    @Test
    @DisplayName("API는 답을 기다리는 질문을 오래된 것부터 주고, 선택지의 번호나 글 하나만 받는다. 작업의 상세에도 질문이 있다")
    fun servesApi() {
        val first: String = id
        insertInquiry("둘째", "[]", minutesAgo = 5)
        assertEquals(listOf("\"label\":\"Q$id\"", "\"label\":\"Q$first\""), Regex("\"label\":\"Q\\d+\"").findAll(get("/inquiries")).map { it.value }.toList())

        listOf("{}", """{"option":1,"text":"둘 다"}""", """{"text":"  "}""", """{"text":"${"가".repeat(2001)}"}""").forEach { assertTrue(api("$first/answer", it).let { got -> got.startsWith("400") && "ADE-076" in got }, it) }
        assertTrue("ADE-078" in api("$first/answer", """{"option":3}"""))
        assertTrue("ADE-077" in api("99999999/answer", """{"option":1}"""))
        assertTrue(api("$first/answer", """{"option":1}""").let { it.startsWith("200") && "\"answer\":\"모두 버린다\"" in it })
        assertTrue("ADE-079" in api("$first/answer", """{"option":2}"""))
        assertTrue("\"question\":\"둘째\"" in get("/tasks/tsk_1"))
    }

    private fun insertInquiry(question: String, options: String, minutesAgo: Int = 0) {
        jdbcClient.sql(
            "insert into inquiry (subject_kind, subject_id, repo, issue_number, question, options, recommended, reason, status, asked_at) " +
                "values ('TASK', 'tsk_1', 'octo/sample', 7, ?, ?, 2, '끊기지 않는다', 'OPEN', utc_timestamp(6) - interval ? minute)",
        ).params(question, options, minutesAgo).update()
    }

    private fun reject(request: HttpRequest.Builder, status: Int): Page = client.send(request).also { assertEquals(status, it.response.statusCode(), it.text) }

    private fun send(request: HttpRequest.Builder): String = client.send(request).response.let { "${it.statusCode()} ${it.headers().firstValue("Location").orElse(null)}" }

    private fun get(path: String): String = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofString()).body()

    private fun api(path: String, body: String): String = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/inquiries/$path")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    ).let { "${it.statusCode()} ${it.body()}" }

    private fun status(): String = jdbcClient.sql("select status from task").query(String::class.java).single()

    private fun answer(): String = jdbcClient.sql("select answer from inquiry").query(String::class.java).single()
}
