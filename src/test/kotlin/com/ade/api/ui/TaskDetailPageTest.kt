package com.ade.api.ui

import com.ade.domain.*
import com.ade.AdeProperties
import com.ade.storage.*
import java.time.Instant
import java.time.Clock
import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.testAgent
import java.net.URI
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

// 작업 상세 화면과, 거기서 취소하고 다시 맡기는 것.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TaskDetailPageTest(
    @param:Autowired private val gates: ReviewGateRepository,
    @param:Autowired private val pulls: PullRequestRepository,
    @param:Autowired private val policies: AutoMergeRepository,
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val client = PageClient(port)
    @Test
    @DisplayName("정책 승인은 현재 판정에서만 가능하고 철회하면 이전 화면에서 다시 승인할 수 없다")
    fun recordsGateDecisions() {
        insert("tsk_1", 1, "PR_OPENED")
        jdbcClient.sql("insert into pull_request(task_id, pr_number, state, head_commit, ci_status, person_commits, opened_at) values ('tsk_1', 7, 'OPEN', 'abc', 'PASSED', 0, utc_timestamp(6))").update()
        val id = TaskId("tsk_1")
        val settings = ReviewGate("p", GateMode.ENFORCE, approverId = 7, allowOwnerApproval = true)
        val context = GateContext(1, 7, "abc", "main", "base", 0, settings, 42)
        val record = GateRecord(context, Instant.EPOCH, 0, ReviewDecision(GateStatus.SUCCESS, GateStatus.ACTION_REQUIRED, "승인 대기", true), owner = 7)
        val entry = gates.append(id, record, Instant.EPOCH)
        val owner = Viewer(UserId("u"), WorkspaceId("w"), 7, "owner")
        val properties = AdeProperties(mode = AdeMode.APP, reviewGates = listOf(settings), app = AdeProperties.App(id = 42, operatorId = 7))
        val desk = GateDesk(gates, properties, pulls, policies, AutoMergeLock(), Clock.systemUTC())
        gates.mark(entry.id, "게시 실패")
        assertFalse(checkNotNull(desk.read(id, owner)).mayDecide)
        assertTrue(client.get("/ui/tasks/tsk_1").response.body().contains("게시 실패"))
        gates.mark(entry.id, null)
        assertFalse(checkNotNull(desk.read(id, null)).mayDecide)
        assertTrue(checkNotNull(desk.read(id, owner)).mayDecide)
        desk.decide(id, owner, entry.id, true, "검토함")
        val approved = checkNotNull(gates.latest(id))
        assertEquals("검토함", approved.record.decision?.reason)
        desk.decide(id, owner, approved.id, false, "재검토")
        assertEquals(false, gates.latest(id)?.record?.decision?.approved)
        org.junit.jupiter.api.Assertions.assertThrows(ProjectChangedException::class.java) {
            desk.decide(id, owner, entry.id, true, "이전 화면")
        }
    }


    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("check_progress", "attempt_activity", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task", "issue_title")
            .forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent())
    }

    @Test
    @DisplayName("시도를 새 것부터 보여 주고, 쓴 token과 비용을 더한다. agent의 글에 든 HTML은 글자로만 보인다")
    fun showsAttempts() {
        insert("tsk_1", 1, "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at) values ('tsk_1', 7, 'OPEN', 'PASSED', 2, utc_timestamp(6) - interval 3 hour)").update()
        jdbcClient.sql(
            "insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at, result, finished_at) values ('tsk_1', 1, 'CI', 'c1', 'build', 'log', utc_timestamp(6), 'PUSHED', utc_timestamp(6))",
        ).update()
        jdbcClient.sql("insert into issue_title (repo_key, issue_number, title, read_at) values ('octo/sample', 1, '<i>로그인</i> 고치기', now(6))").update()
        attempt("att_1", 1, "LIMIT_EXCEEDED", complete = false)
        attempt("att_2", 2, "SUCCEEDED", finalResponse = "<script>alert(1)</script> & <b>끝</b>")
        attempt("att_3", 3, "LIMIT_EXCEEDED", fix = 1)
        attempt("att_4", 4, "SUCCEEDED", fix = 1)
        jdbcClient.sql("insert into task_attempt_usage values ('att_1', 'm1', 1000, 0, 0, 0, 1.5), ('att_2', 'm1', 1, 2, 3, 4, 0.004), ('att_2', 'm2', 0, 0, 0, 0, null)").update()
        jdbcClient.sql("insert into task_attempt_quota values ('att_2', 'five_hour', 0.41, 0.43, 'allowed', utc_timestamp(6) + interval 150 minute, 'claude-main', utc_timestamp(6))").update()
        jdbcClient.sql("insert into task_attempt_check (attempt_id, check_order, directory, command) values ('att_2', 0, 'auth', './gradlew unitTest')").update()

        val page: Page = client.get("/ui/tasks/tsk_1")

        assertEquals(200, page.response.statusCode())
        assertEquals("#1 <i>로그인</i> 고치기", page.lines[1])
        assertEquals("PR PR #7 열림 CI 통과 3시간 전에 열었습니다. 사람이 커밋을 2개 더했습니다.", page.line("PR PR"))
        assertEquals("토큰 1,010 , 예상 $1.50 다 세지 못해 실제로는 더 썼을 수 있습니다.", page.line("토큰 1"))
        assertEquals(
            listOf("4번째 실행 에이전트 완료 CI 수정 (build) 1시간 전 , 1분", "3번째 실행 사용 한도 CI 수정 (build) 1시간 전 , 1분", "2번째 실행 에이전트 완료 1시간 전 , 1분 , <$0.01", "1번째 실행 사용 한도 1시간 전 , 1분 , $1.50"),
            page.lines.filter { "번째 실행 " in it },
        )
        assertEquals(listOf("CI 수정 (build) . 푸시함, 방금"), page.lines.filter { "푸시함" in it })
        assertTrue("<script>alert(1)</script> & <b>끝</b>" in page.text)
        assertFalse("<script>alert" in page.html)
        assertEquals("5시간 한도 41% → 43%, 2시간 뒤 초기화", page.line("5시간"))
        assertEquals("m2 0 0 0 0 —", page.line("m2"))
        assertEquals("./gradlew unitTest auth 통과", page.line("./gradlew"))
        // 끝난 작업에는 버튼이 없다.
        assertFalse("<button" in page.html)
    }

    @Test
    @DisplayName("agent의 마지막 응답을 Markdown으로 그리고, 길면 접고, 쓴 그대로의 글도 보여 준다")
    fun rendersFinalResponse() {
        insert("tsk_1", 1, "NO_CHANGES")
        val long: String = "# 한 일\n\n" + "- **고쳤다** [문서](https://ok.example)\n".repeat(40) + "![x](https://ok.example/x.png)\n<img src=x onerror=alert(1)>"
        attempt("att_1", 1, "SUCCEEDED", finalResponse = "짧은 `글`")
        attempt("att_2", 2, "SUCCEEDED", finalResponse = long)
        jdbcClient.sql("update task_attempt set review_parts = '묶음 1 <script>검토</script>' where id = 'att_2'").update()

        val page: Page = client.get("/ui/tasks/tsk_1")

        assertTrue("<div class=\"markdown\" id=\"attempt-1-response\"><p>짧은 <code>글</code></p>" in page.html, page.html)
        assertFalse("id=\"attempt-1-response-fold\"" in page.html)
        assertTrue("<details class=\"fold\" id=\"attempt-2-response-fold\">" in page.html && "<h4>한 일</h4>" in page.html, page.html)
        assertTrue("<strong>고쳤다</strong> <a href=\"https://ok.example\" target=\"_blank\" rel=\"noreferrer nofollow\">문서</a>" in page.html, page.html)
        assertFalse("<img" in page.html.substringAfter("<main"))
        val raw: String = page.html.substringAfter("<pre id=\"attempt-2-response-source\">").substringBefore("</pre>")
        assertEquals(long, HtmlUtils.htmlUnescape(raw))
        assertTrue("묶음별 리뷰 원문" in page.html && "묶음 1 &lt;script&gt;검토&lt;/script&gt;" in page.html, page.html)
    }

    @Test
    @DisplayName("PR을 고칠 차례를 기다리면 아직 시도가 없어도 무엇을 고치는지 보여 준다")
    fun showsWaitingFix() {
        insert("tsk_1", 1, "QUEUED")
        jdbcClient.sql("update task set fix_number = 2").update()
        jdbcClient.sql(
            "insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at) " +
                "values ('tsk_1', 1, 'CI', 'c1', 'build', 'log', utc_timestamp(6)), ('tsk_1', 2, 'CI', 'c2', 'test', 'log', utc_timestamp(6))",
        ).update()

        val fixes: List<String> = client.get("/ui/tasks/tsk_1").lines.filter { it.startsWith("CI 수정") }

        assertEquals(listOf("CI 수정 (test) . 대기 중, 방금", "CI 수정 (build) . 미완료, 방금"), fixes)
    }

    @Test
    @DisplayName("쓴 양을 모르는 시도가 있으면 합계에 그렇게 적는다")
    fun explainsUncountedUsage() {
        insert("tsk_1", 1, "RUNNING")
        attempt("att_1", 1, "SUCCEEDED")
        jdbcClient.sql("insert into task_attempt_usage values ('att_1', 'm1', 1000, 0, 0, 0, 1.5)").update()
        assertEquals("토큰 1,000 , 예상 $1.50", client.get("/ui/tasks/tsk_1").line("토큰 1"))

        attempt("att_2", 2, "INTERRUPTED")
        jdbcClient.sql("update task_attempt set usage_complete = null where id = 'att_2'").update()
        attempt("att_3", 3, "RUNNING")
        assertEquals("토큰 1,000 , 예상 $1.50 실행 중인 것은 끝난 뒤에 더합니다. 다 세지 못해 실제로는 더 썼을 수 있습니다.", client.get("/ui/tasks/tsk_1").line("토큰 1"))
    }

    @Test
    @DisplayName("서버가 검증하는 동안 몇 번째 폴더를 언제부터 실행하는지 보여 준다. 저장소 전체면 폴더를 적지 않고, 끝난 작업에는 없다")
    fun showsCheck() {
        insert("tsk_1", 1, "RUNNING")
        attempt("att_1", 1, "SUCCEEDED")
        assertFalse("개 중" in client.get("/ui/tasks/tsk_1").text)

        jdbcClient.sql("insert into check_progress values ('att_1', 8, 11, 'order<b>', utc_timestamp(6) - interval 190 second)").update()
        val page: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("검증 11개 중 8번째 (3분 전 시작) order<b>", page.line("검증 11개"))
        assertFalse("order<b>" in page.html)

        jdbcClient.sql("update check_progress set directory = '.', number = 1, total = 1").update()
        assertEquals("검증 1개 중 1번째 (3분 전 시작)", client.get("/ui/tasks/tsk_1").line("검증 1개"))

        jdbcClient.sql("update task set status = 'FAILED'").update()
        assertFalse("개 중" in client.get("/ui/tasks/tsk_1").text)
    }

    @Test
    @DisplayName("agent가 도는 동안 마지막으로 한 일과 그때를 보여 준다. 오래 조용하면 언제부터인지 보이고, 끝난 시도의 것은 보이지 않는다. 명령에 든 HTML은 글자다")
    fun showsActivity() {
        insert("tsk_1", 1, "RUNNING")
        attempt("att_1", 1, "RUNNING")
        assertFalse("마지막으로 한 일" in client.get("/ui/tasks/tsk_1").text)

        activity("att_1", "READ", "src/Login.kt", count = 37, secondsAgo = 20)
        val recent: Page = client.get("/ui/tasks/tsk_1")
        assertTrue(Regex("마지막으로 한 일: src/Login.kt 읽기, 2\\d초 전 \\(지금까지 37번\\)").matches(recent.line("마지막으로")), recent.line("마지막으로"))
        // 제목이나 badge가 아니라야, 화면을 새로 고치지 않고 쉬는 동안 바뀌었다고 알리지 않는다(refresh.js).
        assertFalse(Regex("<(h1|h2|legend|button)[^>]*>[^<]*Login\\.kt|badge[^>]*>[^<]*Login\\.kt").containsMatchIn(recent.html))

        activity("att_1", "COMMAND", "echo <script>alert(1)</script> & ./gradlew test", count = 38, secondsAgo = 185)
        val quiet: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("마지막으로 한 일: echo <script>alert(1)</script> & ./gradlew test 실행, 3분 전 (지금까지 38번)", quiet.line("마지막으로"))
        assertFalse("<script>alert" in quiet.html || "멈췄" in quiet.text)
        activity("att_1", "OTHER", "WebFetch", count = 39, secondsAgo = 7200)
        assertEquals("마지막으로 한 일: WebFetch 사용, 2시간 전 (지금까지 39번)", client.get("/ui/tasks/tsk_1").line("마지막으로"))
        activity("att_1", "READ", null, count = 40, secondsAgo = 0)
        assertTrue("마지막으로 한 일: 읽기, " in client.get("/ui/tasks/tsk_1").text)

        // agent는 끝났고 서버가 검증하고 있다.
        jdbcClient.sql("update task_attempt set status = 'SUCCEEDED', finished_at = utc_timestamp(6)").update()
        assertFalse("마지막으로 한 일" in client.get("/ui/tasks/tsk_1").text)
    }

    @Test
    @DisplayName("기다리는 이유를 보여 준다: 차례, 앞의 작업, 쓸 수 없는 자원, 등록하지 않은 에이전트")
    fun showsWaits() {
        insert("tsk_1", 1, "QUEUED")
        assertEquals("차례를 기다립니다.", client.get("/ui/tasks/tsk_1").line("차례"))

        insert("tsk_2", 2, "QUEUED", after = "tsk_1")
        val blocked: Page = client.get("/ui/tasks/tsk_2")
        assertEquals("선행 작업 #1 의 PR이 병합되기를 기다립니다. 지금은 대기 중", blocked.line("선행 작업 #1"))
        assertEquals("/ui/tasks/tsk_1", blocked.href("prior-tsk_1"))
        assertFalse("멈춘 이유" in blocked.text)

        insert("tsk_4", 4, "FAILED")
        insert("tsk_5", 5, "QUEUED", after = "tsk_4")
        insert("tsk_6", 6, "QUEUED", after = "tsk_5")
        val stopped: Page = client.get("/ui/tasks/tsk_6")
        assertEquals("/ui/tasks/tsk_5 /ui/tasks/tsk_4", "${stopped.href("prior-tsk_5")} ${stopped.href("stopped-by")}")
        assertTrue("멈춘 이유: 선행 작업(#4)이 실패했습니다. 그대로 두면 시작하지 않습니다." in stopped.line("멈춘 이유"), stopped.text)
        assertTrue("그 작업을 다시 맡겨 끝나면 이어 갑니다." in stopped.text, stopped.text)

        // 앞의 작업이 여럿이면 저마다 보여 준다. 멈춘 것은 까닭으로만 말한다.
        insert("tsk_7", 7, "QUEUED", after = "tsk_1")
        fun wait(prior: String): Page = jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_7', ?)").param(prior).update().let { client.get("/ui/tasks/tsk_7") }
        val several: Page = wait("tsk_2")
        assertEquals(2, several.lines.count { it.endsWith("의 PR이 병합되기를 기다립니다. 지금은 대기 중") }, several.text)
        val halted: Page = wait("tsk_4")
        assertEquals(listOf(true, true, false), listOf("tsk_1", "tsk_2", "tsk_4").map { "id=\"prior-$it\"" in halted.html })
        assertEquals("/ui/tasks/tsk_4", halted.href("stopped-by"))
        assertFalse("id=\"stop-tsk_4\"" in halted.html)
        insert("tsk_8", 8, "CANCELED")
        val both: Page = wait("tsk_8")
        assertEquals(2, both.lines.count { "멈춘 이유: 선행 작업(#" in it }, both.text)
        assertEquals("/ui/tasks/tsk_4 /ui/tasks/tsk_8", "${both.href("stop-tsk_4")} ${both.href("stop-tsk_8")}")

        // 구독은 한 번에 하나만 실행한다.
        insert("tsk_3", 3, "RUNNING")
        attempt("att_1", 1, "RUNNING", task = "tsk_3")
        assertEquals("claude-main: 동시에 실행할 수 있는 만큼 실행 중입니다.", client.get("/ui/tasks/tsk_1").line("claude-main"))

        registerAgent.execute(testAgent(name = "other"))
        val running: Page = client.get("/ui/tasks/tsk_3")
        assertEquals("에이전트가 이슈를 처리하고 있습니다", running.line("에이전트가"))
        assertFalse("기다립니다" in running.text || "claude-main: " in running.text, running.text)
    }

    @Test
    @DisplayName("상태마다 지금 필요한 것 하나를 맨 위에 보여 준다. 사람이 볼 PR이면 그 PR을 여는 버튼이 있다")
    fun showsWhatToDoNow() {
        insert("tsk_1", 1, "FAILED", failureReason = "검증 실패")
        val failed: Page = client.get("/ui/tasks/tsk_1")
        assertEquals(listOf("작업이 실패했습니다", "검증 실패"), failed.lines.dropWhile { it != "작업이 실패했습니다" }.take(2))
        assertTrue("'그만두기'를 눌러" in failed.line("'다시 시도'를 누르면"))
        // 안내한 버튼은 그 안내와 같은 칸에 있다.
        assertTrue(failed.html.substringAfter("<section class=\"now").substringBefore("</section>").let { "id=\"retry\"" in it && "id=\"dismiss\"" in it }, failed.html)

        insert("tsk_2", 2, "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at) values ('tsk_2', 7, 'OPEN', 'PASSED', 0, utc_timestamp(6))").update()
        fun pullRequest(): Page = client.get("/ui/tasks/tsk_2")
        assertEquals("PR을 검토하고 병합해 주세요 https://github.com/octo/sample/pull/7", "${pullRequest().line("PR을 검토")} ${pullRequest().href("review")}")

        jdbcClient.sql("update pull_request set conflicted = true").update()
        assertEquals("PR의 충돌을 풀어야 합니다", pullRequest().line("PR의 충돌"))
        assertTrue("PR에 /ade 댓글을 작성하면 ADE가 해결합니다." in pullRequest().line("기준 브랜치와 충돌해"))

        jdbcClient.sql("update pull_request set conflicted = false, ci_status = 'FAILED'").update()
        assertEquals("PR의 CI가 실패했습니다", pullRequest().line("PR의 CI"))

        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6)").update()
        assertEquals("PR이 병합되어 끝났습니다", pullRequest().line("PR이 병합"))
        assertFalse("id=\"review\"" in pullRequest().html)

        // 고치는 동안 사람이 병합했으면 더 할 일이 없다.
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '고치지 못했습니다.' where id = 'tsk_2'").update()
        assertEquals("PR이 병합되어 끝났습니다 [dismiss]", "${pullRequest().line("PR이 병합")} ${buttons(pullRequest())}")
        assertEquals("병합 병합됨", steps(pullRequest()).last())

        // 고치기만 취소했으면 PR은 사람이 끝낸다.
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null").update()
        jdbcClient.sql("update task set status = 'CANCELED', failure_reason = null where id = 'tsk_2'").update()
        assertEquals("고치기를 취소했고 PR은 열려 있습니다 https://github.com/octo/sample/pull/7", "${pullRequest().line("고치기를")} ${pullRequest().href("review")}")
    }

    @Test
    @DisplayName("앞의 작업이 사람을 기다리면 그 작업을 열게 한다. 그 앞의 작업이 기다리는 것이어도 같다")
    fun leadsToPriorTask() {
        insert("tsk_1", 1, "ASKED")
        insert("tsk_2", 2, "QUEUED", after = "tsk_1")
        insert("tsk_3", 3, "QUEUED", after = "tsk_2")
        val asked: Page = client.get("/ui/tasks/tsk_3")
        assertEquals("선행 작업(#1)이 답을 기다립니다 /ui/tasks/tsk_1", "${asked.line("선행 작업(#1)")} ${asked.href("stopped-by")}")
        assertTrue("PR이 병합된 뒤 그 사이의 작업까지 차례로 병합되면 자동으로 시작합니다." in asked.text, asked.text)
        assertTrue("PR이 병합되면 자동으로 시작합니다." in client.get("/ui/tasks/tsk_2").text)

        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패' where id = 'tsk_1'").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at) values ('tsk_1', 7, 'OPEN', 'FAILED', 0, utc_timestamp(6))").update()
        assertEquals("선행 작업(#1)의 PR을 끝내야 시작합니다", client.get("/ui/tasks/tsk_2").line("선행 작업(#1)"))

        jdbcClient.sql("update task set status = 'RUNNING', failure_reason = null where id = 'tsk_1'").update()
        val running: Page = client.get("/ui/tasks/tsk_2")
        assertTrue("선행 작업을 기다리는 중" in running.text && "id=\"stopped-by\"" !in running.html, running.text)
    }

    @Test
    @DisplayName("지나온 단계와 지금의 단계를 보여 준다. 기록이 없는 검증과 CI는 단계에 넣지 않는다")
    fun showsSteps() {
        insert("tsk_1", 1, "QUEUED")
        assertEquals(listOf("[대기 방금]", "실행", "PR", "병합"), steps(client.get("/ui/tasks/tsk_1")))

        jdbcClient.sql("update task set status = 'FAILED'").update()
        attempt("att_1", 1, "SUCCEEDED")
        jdbcClient.sql("update task_attempt set rejected = true, check_failure = '실패한 출력'").update()
        assertEquals(listOf("대기 방금", "실행 1회", "[검증 실패]", "PR", "병합"), steps(client.get("/ui/tasks/tsk_1")))

        // 검증까지 통과했는데 실패했으면 push하거나 PR을 열다 실패했다.
        jdbcClient.sql("update task_attempt set rejected = false, check_failure = null").update()
        jdbcClient.sql("insert into task_attempt_check (attempt_id, check_order, directory, command) values ('att_1', 0, '.', './gradlew test')").update()
        assertEquals(listOf("검증 통과", "[PR 실패]", "병합"), steps(client.get("/ui/tasks/tsk_1")).takeLast(3))

        // PR을 고치는 시도는 처음 맡은 일의 시도로 세지 않는다.
        jdbcClient.sql("update task set status = 'RUNNING', fix_number = 1").update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at) values ('tsk_1', 7, 'OPEN', 'FAILED', 0, utc_timestamp(6))").update()
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, created_at) values ('tsk_1', 1, 'CI', 'c1', 'build', 'log', utc_timestamp(6))").update()
        attempt("att_2", 2, "RUNNING", fix = 1)
        assertEquals(listOf("대기 방금", "실행 1회", "검증 통과", "PR #7", "[CI 수정 중, 1시간]", "병합"), steps(client.get("/ui/tasks/tsk_1")))

        jdbcClient.sql("update task set status = 'PR_OPENED'").update()
        jdbcClient.sql("update pull_request set ci_status = 'PASSED'").update()
        assertEquals(listOf("CI 통과", "[병합 검토 중]"), steps(client.get("/ui/tasks/tsk_1")).takeLast(2))

        jdbcClient.sql("update pull_request set state = 'CLOSED', ended_at = utc_timestamp(6)").update()
        assertEquals("병합 닫힘", steps(client.get("/ui/tasks/tsk_1")).last())
    }

    @Test
    @DisplayName("취소하고 다시 맡기면 그 작업의 화면으로 돌아온다. 할 수 있는 버튼만 보인다")
    fun cancelsAndRetries() {
        insert("tsk_1", 1, "QUEUED")
        assertEquals(listOf("cancel"), buttons(client.get("/ui/tasks/tsk_1")))

        assertEquals("302 /ui/tasks/tsk_1", post("/ui/tasks/tsk_1/cancel"))
        val canceled: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("#1 취소됨", "${canceled.line("#1")} ${canceled.lines[canceled.lines.indexOf("#1") + 1].substringBefore(" 다시 시도")}")
        assertEquals(listOf("retry"), buttons(canceled))

        assertEquals("302 /ui/tasks/tsk_1", post("/ui/tasks/tsk_1/retry"))
        assertEquals("QUEUED", jdbcClient.sql("select status from task where id = 'tsk_1'").query(String::class.java).single())

        // 실행 중이면 취소를 받아 두고, 받은 뒤에는 버튼이 없다.
        insert("tsk_2", 2, "RUNNING")
        assertEquals("302 /ui/tasks/tsk_2", post("/ui/tasks/tsk_2/cancel"))
        val canceling: Page = client.get("/ui/tasks/tsk_2")
        assertTrue("취소 중" in canceling.text)
        assertEquals(emptyList<String>(), buttons(canceling))

        // push를 시작했으면 취소할 수 없다.
        insert("tsk_3", 3, "RUNNING")
        jdbcClient.sql("update task set cancel_state = 'CLOSED' where id = 'tsk_3'").update()
        assertEquals(emptyList<String>(), buttons(client.get("/ui/tasks/tsk_3")))
    }

    @Test
    @DisplayName("화면을 연 뒤에 상태가 바뀌어 할 수 없으면 이유를 보여 준다. 없는 작업은 404다")
    fun explainsRejection() {
        insert("tsk_1", 1, "FAILED", failureReason = "검증 실패\n자세한 출력")
        insert("tsk_2", 1, "QUEUED")

        assertEquals("302 /ui/tasks/tsk_1?error=ADE-008", post("/ui/tasks/tsk_1/cancel"))
        assertEquals("302 /ui/tasks/tsk_1?error=ADE-007", post("/ui/tasks/tsk_1/retry"))
        val page: Page = client.get("/ui/tasks/tsk_1?error=ADE-007")
        assertEquals("같은 범위의 다른 작업이 진행 중입니다. 닫기", page.line("같은 범위"))
        assertTrue("검증 실패\n자세한 출력" in page.html)
        assertFalse("닫기" in client.get("/ui/tasks/tsk_1?error=x").text)

        assertEquals("404", post("/ui/tasks/none/cancel"))
        val missing: Page = client.get("/ui/tasks/none")
        assertEquals("404 작업이 없습니다.", "${missing.response.statusCode()} ${missing.line("작업이")}")
        assertEquals("405", client.get("/ui/tasks/tsk_1/cancel").response.statusCode().toString())
    }

    @Test
    @DisplayName("목록에서 열면 돌아갈 목록을 주소에 적고, 버튼을 누르거나 거절된 뒤에도 지킨다. 주소로 열면 그 저장소의 목록이다")
    fun returnsToList() {
        insert("tsk_1", 1, "FAILED", failureReason = "검증 실패")
        insert("tsk_2", 2, "QUEUED", after = "tsk_1")
        fun open(path: String, referer: String): String = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Referer", "http://127.0.0.1:$port$referer")).response
            .let { "${it.statusCode()} ${it.headers().firstValue("Location").orElse(null)}" }

        val direct: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("← 작업 목록으로 octo/sample", direct.line("←"))
        assertEquals("/ui/tasks?repo=octo%2Fsample#tsk_1 /ui/tasks?repo=octo%2Fsample", "${direct.href("back")} ${direct.href("repo")}")
        assertEquals(direct.href("back"), client.get("/ui/tasks/tsk_1?back=//evil.example").href("back"))
        // refresh.js가 같은 주소를 다시 읽는다. 옮겨 가면 로그인이 끝난 것으로 안다.
        assertEquals("200 null", open("/ui/tasks/tsk_1", referer = "/ui/tasks/tsk_1"))

        val address = "/ui/tasks/tsk_1?back=%2Fui%2Ftasks%3Fstage%3DFAILED%26page%3D2%23tsk_1"
        assertEquals("302 $address", open("/ui/tasks/tsk_1", referer = "/ui/tasks?stage=FAILED&page=2"))
        val page: Page = client.get(address)
        assertEquals("← 실패 목록으로 octo/sample", page.line("←"))
        assertEquals("/ui/tasks?stage=FAILED&page=2#tsk_1", page.href("back"))
        assertEquals("302 ${address.replace("tasks/tsk_1", "tasks/tsk_2")}", open("/ui/tasks/tsk_2", referer = address))

        val retry = PageForm(page, "retry")
        fun press(): String = client.send(retry.request(port)).response.let { "${it.statusCode()} ${it.headers().firstValue("Location").orElse(null)}" }
        assertEquals("302 $address", press())
        assertEquals("302 $address&error=ADE-006", press())
        val rejected: Page = client.get("$address&error=ADE-006")
        assertEquals("/ui/tasks?stage=FAILED&page=2#tsk_1 $address", "${rejected.href("back")} ${rejected.href("close-alert")}")
    }

    @Test
    @DisplayName("다시 맡기기 전에 지금까지 쓴 금액과 새 상한, 어디서 시작하는지, 이 작업을 기다리게 될 작업을 보여 준다. 다시 맡길 수 없으면 보이지 않는다")
    fun previewsRetry() {
        insert("tsk_1", 1, "FAILED")
        insert("tsk_2", 2, "QUEUED", after = "tsk_1")
        insert("tsk_3", 1, "CANCELED")
        insert("tsk_4", 4, "CANCELED", after = "tsk_3")
        val fresh: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("쓴 비용 아직 쓴 것이 없습니다.", fresh.line("쓴 비용"))
        assertEquals("새 상한 $5.00 (추정). 앞에서 쓴 것과 따로 새로 셉니다.", fresh.line("새 상한"))
        assertEquals("시작 에이전트를 처음부터 다시 실행합니다.", fresh.line("시작 에이전트"))
        assertTrue("이 작업이 끝나야 시작합니다." in fresh.text)
        assertEquals("/ui/tasks/tsk_2", fresh.href("retry-next-tsk_2"))
        assertFalse("retry-next-tsk_4" in fresh.html)

        // 새로 맡긴 작업(tsk_1)이 멈춰 그것을 기다리던 작업은 옛 작업을 다시 맡기면 옛 작업을 기다린다.
        val old: Page = client.get("/ui/tasks/tsk_3")
        assertEquals("다음 작업 이 작업이 끝나야 시작합니다. #2 지금은 멈춘 다른 작업을 기다립니다. 다시 시도하면 이 작업을 기다립니다.", old.line("다음 작업"))
        assertEquals("302 /ui/tasks/tsk_3", post("/ui/tasks/tsk_3/retry"))
        assertEquals("tsk_3", jdbcClient.sql("select prior_id from task_prior where task_id = 'tsk_2'").query(String::class.java).single())

        // 이 서버는 작업을 실행하지 않아, 끝낸 결과가 남아 있는지 모른다. 금액을 모르는 시도도 있다.
        attempt("att_1", 1, "SUCCEEDED")
        assertEquals("시작 남은 결과에서 이어 갈지 처음부터 할지는 시작할 때 정합니다.", client.get("/ui/tasks/tsk_1").line("시작 남은"))
        jdbcClient.sql("insert into task_attempt_usage values ('att_1', 'm1', 1000, 0, 0, 0, 6.5)").update()
        attempt("att_2", 2, "INTERRUPTED")
        jdbcClient.sql("update task_attempt set usage_complete = null where id = 'att_2'").update()
        assertEquals("쓴 비용 $6.50 (추정). 다 세지 못해 실제로는 더 썼을 수 있습니다.", client.get("/ui/tasks/tsk_1").line("쓴 비용"))
        jdbcClient.sql("delete from task_attempt_usage").update()
        assertEquals("쓴 비용 쓴 비용을 알 수 없습니다.", client.get("/ui/tasks/tsk_1").line("쓴 비용"))

        // 그사이 다른 곳에서 다시 맡겼으면 영향도 버튼도 없고, 누른 것은 받지 않는다.
        assertFalse("쓴 비용" in client.get("/ui/tasks/tsk_3").text)
        assertEquals("302 /ui/tasks/tsk_3?error=ADE-006", post("/ui/tasks/tsk_3/retry"))
    }

    @Test
    @DisplayName("이 작업을 기다리게 될 작업이 많으면 다섯 개만 보여 주고 나머지는 수로 적는다")
    fun limitsFollowers() {
        insert("tsk_1", 1, "FAILED")
        (2..8).forEach { insert("tsk_$it", it, "QUEUED", after = "tsk_1") }
        val page: Page = client.get("/ui/tasks/tsk_1")
        assertEquals("5 외 2개", "${Regex("id=\"retry-next-").findAll(page.html).count()} ${page.line("외 2")}")
    }

    // 지금의 단계는 []로 묶는다.
    @Test
    @DisplayName("바꾼 것 없이 끝난 작업은 어디까지 확인했는지 보여 준다. 확인하지 못했으면 끝난 것으로 할 수 있고, 기다리는 작업의 화면은 왜 멈췄고 어떻게 이어 가는지 말한다")
    fun showsNoChange() {
        insert("tsk_old", 9, "NO_CHANGES")
        assertFalse("id=\"no-change\"" in client.get("/ui/tasks/tsk_old").html)
        assertEquals("303 /ui/tasks/tsk_old?error=ADE-092".substring(4), post("/ui/tasks/tsk_old/accept").substringAfter(' ').substringAfter(port.toString()))

        insert("tsk_1", 1, "NO_CHANGES")
        insert("tsk_2", 2, "QUEUED", after = "tsk_1")
        jdbcClient.sql("update task set no_change_result = 'UNCONFIRMED', no_change_note = '<b>검증</b>이 실패했습니다.', no_change_reason = '<i>이미</i> 있다', no_change_evidence = 'a.kt:1 하나\nb.kt' where id = 'tsk_1'").update()
        val page: Page = client.get("/ui/tasks/tsk_1")
        assertTrue("변경 없음 확인 필요" in page.text && "내 차례" in page.lines, page.text)
        assertTrue("코드 변경 없이 끝났지만, 정말 변경할 내용이 없는지 확인하지 못했습니다" in page.lines && "변경할 내용이 없어 PR 없이 끝났습니다" !in page.text, page.text)
        listOf("정말 변경할 내용이 없는지 확인하지 못했습니다.", "<b>검증</b>이 실패했습니다.", "<i>이미</i> 있다", "a.kt:1 하나", "b.kt").forEach { assertTrue(it in page.lines, "$it\n${page.text}") }
        assertFalse("<b>검증" in page.html || "<i>이미" in page.html)
        assertTrue("작업 1개가 이 작업을 기다리느라 시작하지 못하고 있습니다." in page.text, page.text)
        assertTrue("아니면 이슈에 /ade로 다시 맡겨 주세요." in page.text, page.text)
        assertEquals(listOf("accept"), buttons(page))
        // 범위를 정한 작업은 이슈의 댓글로 다시 맡겨도 기다리는 작업이 이어지지 않는다.
        jdbcClient.sql("update task set scope = 'auth' where id = 'tsk_1'").update()
        val scoped: Page = client.get("/ui/tasks/tsk_1")
        assertTrue("\"완료로 처리\"를 눌러 주세요." in scoped.text && "/ade로" !in scoped.text, scoped.text)
        jdbcClient.sql("update task set scope = '' where id = 'tsk_1'").update()

        val waiting: Page = client.get("/ui/tasks/tsk_2")
        assertTrue("선행 작업(#1)이 코드 변경 없이 끝났지만, 정말 변경할 내용이 없는지 확인하지 못했습니다. 그대로 두면 시작하지 않습니다." in waiting.line("멈춘 이유"), waiting.text)
        assertTrue("\"완료로 처리\"를 누르거나, 그 이슈에 /ade로 다시 맡기면 이어 갑니다." in waiting.text, waiting.text)
        assertEquals("/ui/tasks/tsk_1", waiting.href("stopped-by"))
        assertTrue("선행 작업(#1)이 코드 변경 없이" in client.get("/ui/tasks").text)

        repeat(2) { assertTrue(post("/ui/tasks/tsk_1/accept").endsWith("/ui/tasks/tsk_1")) }
        val accepted: Page = client.get("/ui/tasks/tsk_1")
        assertTrue("변경 없음 사람이 확인함" in accepted.text && "내 차례" !in accepted.lines, accepted.text)
        assertTrue("방금 완료로 처리했습니다." in accepted.lines && "<b>검증</b>이 실패했습니다." in accepted.lines, accepted.text)
        assertEquals(emptyList<String>(), buttons(accepted))
        assertEquals("차례를 기다립니다.", client.get("/ui/tasks/tsk_2").line("차례"))
    }

    private fun steps(page: Page): List<String> = Regex("<li([^>]*)>(.*?)</li>", RegexOption.DOT_MATCHES_ALL).findAll(page.html.substringAfter("<ol class=\"flow\">").substringBefore("</ol>"))
        .map { it.groupValues[1] to it.groupValues[2].replace(Regex("<[^>]*>"), " ").trim().replace(Regex("\\s+"), " ") }
        .map { (attributes: String, text: String) -> if ("aria-current=\"step\"" in attributes) "[$text]" else text }.toList()

    private fun buttons(page: Page): List<String> = Regex("<button id=\"([a-z]+)\"").findAll(page.html).map { it.groupValues[1] }.toList()

    // 응답의 상태와, 옮겨 가라는 주소.
    private fun post(path: String): String {
        val page: Page = client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).POST(HttpRequest.BodyPublishers.noBody()))
        return listOfNotNull(page.response.statusCode().toString(), page.response.headers().firstValue("Location").orElse(null)).joinToString(" ")
    }

    private fun insert(id: String, issue: Int, status: String, after: String? = null, failureReason: String? = null) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, failure_reason, created_at, updated_at) " +
                "values (:id, 'octo/sample', :issue, '', 'kotlin-backend', 'develop', :status, :reason, utc_timestamp(6), utc_timestamp(6))",
        ).param("id", id).param("issue", issue).param("status", status).param("reason", failureReason).update()
        if (after != null) jdbcClient.sql("insert into task_prior (task_id, prior_id) values (?, ?)").params(id, after).update()
    }

    private fun activity(attempt: String, kind: String, target: String?, count: Int, secondsAgo: Int) {
        jdbcClient.sql("replace into attempt_activity (attempt_id, kind, target, action_count, acted_at) values (:attempt, :kind, :target, :count, utc_timestamp(6) - interval :ago second)")
            .param("attempt", attempt).param("kind", kind).param("target", target).param("count", count).param("ago", secondsAgo).update()
    }

    // 한 시간 전에 시작해 1분 동안 실행했다.
    private fun attempt(id: String, number: Int, status: String, task: String = "tsk_1", fix: Int = 0, finalResponse: String? = null, complete: Boolean = true) {
        jdbcClient.sql(
            """
            insert into task_attempt (id, task_id, attempt_number, fix_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at, final_response, usage_complete)
            values (:id, :task, :number, :fix, :status, 'kotlin-backend', 'CLAUDE_CLI', 'm1', 'claude-main', 'SUBSCRIPTION', utc_timestamp(6) - interval 60 minute,
                    if(:status = 'RUNNING', null, utc_timestamp(6) - interval 59 minute), :response, :complete)
            """,
        ).param("id", id).param("task", task).param("number", number).param("fix", fix).param("status", status).param("response", finalResponse)
            .param("complete", if (status == "RUNNING") null else complete).update()
    }
}
