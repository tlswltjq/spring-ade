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
        registerAgent.execute(testAgent())
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, created_at, updated_at) " +
                "values ('tsk_1', 'octo/sample', 7, '', 'kotlin-backend', 'develop', 'ASKED', utc_timestamp(6), utc_timestamp(6))",
        ).update()
        insertInquiry("지난 <b>토큰</b>을 어떻게 할까?", """["모두 버린다", "기한까지 둔다"]""")
    }

    @AfterEach
    fun clean() = listOf("inquiry", "reply", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("작업 상세에서 선택지를 골라 답하면 그 화면으로 돌아오고, 작업은 다시 기다린다. 모델의 글에 든 HTML은 글자로만 보인다")
    fun answersOnTask() {
        val page: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("답변 필요", page.lines[page.lines.indexOf("#7") + 1].substringBefore(" 취소"))
        assertTrue("Q$id. 지난 <b>토큰</b>을 어떻게 할까?" in page.text, page.text)
        // 안내에서 "1번"처럼 말하므로 GitHub 댓글과 같은 번호를 표시한다.
        assertTrue("1. 모두 버린다" in page.text && "2. 기한까지 둔다 (추천)" in page.text && "추천 이유: 끊기지 않는다" in page.text, page.text)
        assertFalse("<b>토큰" in page.html)

        assertEquals("302 /ui/tasks/tsk_1", send(PageForm(page, "inquiry-$id-send").request(port, "option" to "2")))
        val answered: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("답: 기한까지 둔다 방금", answered.line("답:"))
        assertFalse("inquiry-$id-send" in answered.html)
        assertEquals("QUEUED", status())
    }

    @Test
    @DisplayName("묻는 까닭은 Markdown으로 그리고, 길어도 접지 않는다. 거기에 든 HTML은 글자로만 보인다")
    fun showsBackground() {
        jdbcClient.sql("update inquiry set background = ?").param("**결제** 규칙이 바뀐다. <b>둘</b>을 본다.\n\n- `Pay.kt`\n${"- 줄\n".repeat(40)}- 끝").update()
        listOf("/ui/tasks/tsk_1", "/ui/inbox").map { client.get(it) }.forEach { page ->
            assertTrue("<strong>결제</strong> 규칙이 바뀐다." in page.html && "<code>Pay.kt</code>" in page.html && "<b>둘</b>을 본다." in page.text, page.html)
            assertFalse("<b>둘" in page.html || "inquiry-$id-background-fold" in page.html)
        }
    }

    @Test
    @DisplayName("보낼 수 없는 답이면 적은 것을 두고 이유를 보여 준다. 고친 뒤 보내면 처음의 화면으로 돌아간다")
    fun keepsTyped() {
        val form = PageForm(client.get("/ui/tasks/tsk_1"), "inquiry-$id-send")
        assertEquals("답을 고르거나 적어 주세요.", reject(form.request(port), 400).line("답을 고르거나"))
        reject(form.request(port, "option" to "other"), 400).line("다른 답을 고르고")
        reject(form.request(port, "option" to "9"), 400).line("그 번호의 선택지가")
        reject(form.request(port, "option" to "x"), 400).line("없는 선택지입니다")
        reject(form.request(port, "option" to "x", "text" to "적은 것"), 400).line("없는 선택지입니다")
        assertEquals("답은 2000자까지 적습니다. 1자를 줄입니다.", reject(form.request(port, "option" to "other", "text" to "가".repeat(2001)), 400).line("답은 2000자까지"))
        val typed: String = "일주일만 </textarea> 둔다" + "가".repeat(2000)
        val long: Page = reject(form.request(port, "option" to "1", "text" to typed), 400)
        assertEquals("답은 고른 선택지까지 합쳐 2000자까지 적습니다. ${"모두 버린다\n덧붙인 말: ".length + typed.length - 2000}자를 줄입니다.", long.line("답은 고른"))
        assertEquals("ASKED", status())
        assertFalse("refresh.js" in long.html)

        val again = PageForm(long, "inquiry-$id-send")
        assertEquals("1 $typed", "${again.fields["option"]} ${again.fields["text"]}")
        assertEquals("302 /ui/tasks/tsk_1", send(again.request(port, "option" to "other", "text" to "일주일만 </textarea> 둔다")))
        assertEquals("일주일만 </textarea> 둔다", answer())
    }

    @Test
    @DisplayName("선택지를 고르고 적은 것은 조건으로 덧붙는다. 칸에 그렇다고 적혀 있고, 합쳐서 2000자까지 받는다. 고르지 않고 적으면 그것이 답이다")
    fun addsCondition() {
        val page: Page = client.get("/ui/tasks/tsk_1")
        assertTrue("선택지를 골랐으면 여기에 적은 것이 그 답에 조건으로 덧붙습니다. ‘다른 답’을 골랐거나 고르지 않았으면" in page.text, page.text)
        assertTrue("data-answer=\"기한까지 둔다\"" in page.html && "data-limit=\"2000\"" in page.html, page.html)
        assertFalse("maxlength" in page.html)

        val form = PageForm(page, "inquiry-$id-send")
        val head = "기한까지 둔다\n덧붙인 말: "
        reject(form.request(port, "option" to "2", "text" to "가".repeat(2001 - head.length)), 400).line("답은 고른 선택지까지 합쳐 2000자까지 적습니다. 1자를 줄입니다.")
        assertEquals("302 /ui/tasks/tsk_1", send(form.request(port, "option" to "2", "text" to " 일주일만\r\n" + "가".repeat(1995 - head.length) + "\r\n")))
        assertEquals(head + "일주일만\n" + "가".repeat(1995 - head.length), answer())
        assertEquals("2", jdbcClient.sql("select answered_option from inquiry").query(String::class.java).single())

        // 선택지가 없으면 덧붙일 것도 없다.
        insertInquiry("무엇으로 할까?", "[]")
        val free: Page = client.get("/ui/inquiries/$id")
        assertFalse("조건" in free.text, free.text)
        clean()
        ask()
        assertEquals("302 /ui/tasks/tsk_1", send(PageForm(client.get("/ui/tasks/tsk_1"), "inquiry-$id-send").request(port, "text" to "적기만 한 답")))
        assertEquals("적기만 한 답", answer())
    }

    @Test
    @DisplayName("화면을 연 뒤에 다른 곳에서 답했거나 취소했으면 이유와 지금의 답을 보여 준다. 없는 질문은 404다")
    fun explainsLateAnswer() {
        val form = PageForm(client.get("/ui/inquiries/$id"), "inquiry-$id-send")
        assertEquals("200", api("$id/answer", """{"text":"먼저 온 답"}""").substringBefore(' '))
        val late: Page = reject(form.request(port, "option" to "2", "text" to "일주일만"), 409)
        // 받지 않은 답도 사라지지 않는다. 더 보낼 것이 아니라 떠날 때 묻지는 않는다.
        assertTrue("받지 않은 답: 기한까지 둔다\n덧붙인 말: 일주일만" in late.html && "data-unsent" !in late.html, late.html)
        late.line("먼저 온 다른 답이")
        assertEquals("답: 먼저 온 답 방금", late.line("답:"))
        // 선택지를 고르지 않고 적은 글도 남는다.
        reject(form.request(port, "option" to "other", "text" to "늦게 <적은> 답"), 409).line("받지 않은 답: 늦게 <적은> 답")

        insertInquiry("다시 묻는다", "[]")
        jdbcClient.sql("update inquiry set status = 'WITHDRAWN', closed_at = asked_at where id = $id").update()
        reject(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/inquiries/$id/answer?text=1")).POST(HttpRequest.BodyPublishers.noBody()), 409).apply { line("물은 일이 끝나거나") }.line("받지 않은 답: 1")
        client.get("/ui/inquiries/$id").line("일이 끝났거나 달라져")
        assertEquals("404 질문이 없습니다.", client.get("/ui/inquiries/99999999").let { "${it.response.statusCode()} ${it.line("질문이")}" })
    }

    @Test
    @DisplayName("답하지 않고 끝난 질문도 선택지를 번호 목록으로 보여 준다")
    fun numbersOptionsOfWithdrawn() {
        jdbcClient.sql("update inquiry set status = 'WITHDRAWN', closed_at = asked_at where id = $id").update()

        val html: String = client.get("/ui/inquiries/$id").html
        val list: String = checkNotNull(Regex("""<ol class="choices">(.*?)</ol>""", RegexOption.DOT_MATCHES_ALL).find(html), { html }).groupValues[1]
        assertEquals(listOf("모두 버린다", "기한까지 둔다 (추천)"), Regex("<li>([^<]*)</li>").findAll(list).map { it.groupValues[1] }.toList())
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
    @DisplayName("API는 답을 기다리는 질문을 오래된 것부터 주고, 선택지의 번호나 글, 또는 둘을 함께 받는다. 작업의 상세에도 질문이 있다")
    fun servesApi() {
        val first: String = id
        insertInquiry("둘째", "[]", minutesAgo = 5)
        assertEquals(listOf("\"label\":\"Q$id\"", "\"label\":\"Q$first\""), Regex("\"label\":\"Q\\d+\"").findAll(get("/inquiries")).map { it.value }.toList())

        listOf("{}", """{"option":1,"text":" "}""", """{"option":1,"text":"${"가".repeat(1990)}"}""", """{"text":"  "}""", """{"text":"${"가".repeat(2001)}"}""").forEach { assertTrue(api("$first/answer", it).let { got -> got.startsWith("400") && "ADE-076" in got }, it) }
        assertTrue("ADE-078" in api("$first/answer", """{"option":3}"""))
        assertTrue("ADE-077" in api("99999999/answer", """{"option":1}"""))
        val body = """{"option":1,"text":" 관리자는 뺀다 "}"""
        repeat(2) { assertTrue(api("$first/answer", body).let { it.startsWith("200") && "\"answer\":\"모두 버린다\\n덧붙인 말: 관리자는 뺀다\",\"answeredOption\":1" in it }, api("$first/answer", body)) }
        // 줄바꿈의 모양만 다른 답은 같은 답이다.
        val second: String = id
        listOf("a\\r\\nb", "a\\nb").forEach { text -> assertTrue(api("$second/answer", """{"text":"$text"}""").let { it.startsWith("200") && "\"answer\":\"a\\nb\"" in it }, text) }
        listOf("""{"option":2}""", """{"option":1}""", """{"option":1,"text":"관리자도"}""", """{"text":"관리자는 뺀다"}""").forEach { assertTrue("ADE-079" in api("$first/answer", it), it) }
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
