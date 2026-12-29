package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.testAgent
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

// 작업 현황 화면. 설정에 등록한 저장소는 octo/sample 하나고, 나머지는 등록에서 뺀 저장소처럼 작업만 남아 있다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TaskListPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val client = PageClient(port)

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task", "issue_title").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("작업과 PR의 상태를 함께 보고 저장소마다 단계별로 센다")
    fun countsByStage() {
        // 맡을 에이전트가 없으면 기다리는 작업도 내 차례다.
        registerAgent.execute(testAgent())
        insert(1, "QUEUED")
        insert(2, "RUNNING")
        insert(3, "PUSHED")
        insert(4, "PR_OPENED", pullRequest = "OPEN")
        insert(5, "PR_OPENED", pullRequest = "OPEN")
        insert(6, "PR_OPENED", pullRequest = "MERGED")
        insert(7, "PR_OPENED", pullRequest = "CLOSED")
        insert(8, "NO_CHANGES")
        insert(9, "CANCELED")
        insert(10, "FAILED", pullRequest = "OPEN")
        insert(11, "FAILED", repo = "octo/other")
        insert(12, "ASKED", repo = "octo/other")

        val page: Page = client.get("/ui/tasks")
        assertEquals(200, page.response.statusCode())
        // 체험에서만 보여 주는 글(ade.notice)이다.
        assertFalse("class=\"notice\"" in page.html)
        // 프로젝트의 화면은 로그인이 있는 서버(ade.mode=app)에만 있다.
        assertFalse("/ui/projects" in page.html)
        assertEquals(404, client.get("/ui/projects").response.statusCode())
        // 메뉴에는 지금 보는 곳을 표시한다.
        assertEquals(listOf("할 일 4" to false, "작업" to true, "분석" to false, "에이전트" to false), page.menu)
        // 할 일의 화면은 로그인이 없는 서버에도 있다. 프로젝트 대신 저장소의 이름을 보여 준다.
        val inbox: Page = client.get("/ui/inbox")
        assertEquals(listOf("#4", "#5", "#10", "#11"), inbox.lines.map { it.substringBefore(' ') }.filter { it.startsWith("#") }.sortedBy { it.drop(1).toInt() }, inbox.text)
        assertTrue("octo/other 실패" in inbox.line("#11 "), inbox.text)
        // 저장소의 이름 뒤에 첫 단계가 이어진다. 끝난 것은 저장소의 줄에 없다.
        val rows: List<String> = page.lines.takeWhile { it != "전체 저장소" }
        assertEquals(
            listOf("작업", "octo/other 대기 중 0", "실행 중 0", "답변 필요 1", "검토 중 0", "실패 1", "octo/sample 대기 중 1", "실행 중 2", "답변 필요 0", "검토 중 2", "실패 1"), rows,
        )
        assertEquals("전체 12 대기 중 1 실행 중 2 답변 필요 1 검토 중 2 실패 2 종료 4", page.line("전체 12"))
        assertEquals(
            listOf("병합됨", "닫힘", "변경 없음", "취소됨"),
            (6..9).map { issue -> row(page, issue).substringAfter("octo/sample ").substringBefore(" 기본 에이전트").substringBefore(" PR #") },
        )
        // 센 것과 거른 것이 같다.
        assertEquals(
            listOf("waiting" to listOf(1), "running" to listOf(2, 3), "question" to listOf(12), "review" to listOf(4, 5), "failed" to listOf(10, 11), "ended" to listOf(6, 7, 8, 9)),
            listOf("waiting", "running", "question", "review", "failed", "ended").map { it to issues(client.get(page.href("stage-$it"))).sorted() },
        )
    }

    @Test
    @DisplayName("저장소와 단계로 거르고, 거른 것을 link로 이어 간다. 다른 단계의 수는 고른 저장소의 것이다")
    fun filters() {
        insert(1, "QUEUED")
        insert(2, "FAILED")
        insert(3, "FAILED", repo = "octo/other")

        val repo: Page = client.get(client.get("/ui/tasks").href("repo-octo/sample"))
        assertEquals("전체 2 대기 중 1 실행 중 0 답변 필요 0 검토 중 0 실패 1 종료 0", repo.line("전체 2"))
        val failed: Page = client.get(repo.href("stage-failed"))
        assertEquals("#2 실패 내 차례 기본 에이전트 방금", failed.lines.single { "#" in it })
        assertEquals("여기에 해당하는 작업이 없습니다. 등록한 저장소의 이슈에 /ade 댓글을 쓰면 맡길 수 있습니다.", client.get("/ui/tasks?repo=none%26x").line("여기에"))
        listOf("stage=none", "page=x", "repo=%FF").forEach {
            assertEquals(400, client.get("/ui/tasks?$it").also { page -> page.line("화면을 열 수 없습니다") }.response.statusCode(), it)
        }
    }

    @Test
    @DisplayName("앞의 작업을 기다리는 것, 실패한 이유, CI, PR을 고치는 것을 함께 보여 준다")
    fun showsNotes() {
        jdbcClient.sql("insert into issue_title (repo_key, issue_number, title, read_at) values ('octo/sample', 1, '<i>첫</i> 이슈', now(6)), ('octo/other', 3, '다른 저장소의 것', now(6))").update()
        insert(1, "PR_OPENED", pullRequest = "OPEN", ci = "FAILED")
        insert(2, "QUEUED", after = 1)
        insert(3, "PR_OPENED", pullRequest = "MERGED", ci = "PASSED")
        insert(4, "QUEUED", after = 3)
        insert(5, "FAILED", failureReason = "검증 실패: <b>auth</b>\n출력")
        insert(6, "RUNNING", pullRequest = "OPEN", fixNumber = 1)
        registerAgent.execute(testAgent())
        jdbcClient.sql("update task set instruction = '\n  첫 줄\n둘째 줄', scope = 'auth', agent_name = 'kotlin-backend' where issue_number = 5").update()

        val page: Page = client.get("/ui/tasks")
        fun row(issue: Int): String = row(page, issue)
        assertEquals("#1 <i>첫</i> 이슈 octo/sample 검토 중 내 차례 PR #101 CI 실패 기본 에이전트 방금", row(1))
        assertEquals("#2 선행 작업(#1)이 끝나면 시작합니다 octo/sample 대기 중 선행 작업 차례 기본 에이전트 방금", row(2))
        // 끝난 PR의 CI는 더 볼 것이 없다.
        assertEquals("#3 octo/sample 병합됨 PR #103 기본 에이전트 방금", row(3))
        assertEquals("#4 순서가 되면 시작합니다 octo/sample 대기 중 ADE 차례 기본 에이전트 방금", row(4))
        assertEquals("#5 auth 첫 줄 검증 실패: <b>auth</b> octo/sample 실패 내 차례 kotlin-backend 방금", row(5))
        assertFalse("<b>" in page.html)
        // 직접 처리할 작업은 다른 작업과 다르게 강조한다.
        assertEquals(listOf("ADE 차례", "내 차례", "ADE 차례", "선행 작업 차례", "내 차례"), Regex("<span class=\"who( mine)?\">([^<]*)</span>").findAll(page.html).map { it.groupValues[2] }.toList())
        assertEquals(setOf("내 차례"), Regex("<span class=\"who mine\">([^<]*)</span>").findAll(page.html).map { it.groupValues[1] }.toSet())
        assertEquals("#6 PR 후속 작업 octo/sample 실행 중 ADE 차례 PR #106 기본 에이전트 방금", row(6))
    }

    @Test
    @DisplayName("병합한 PR에는 그 뒤 기준 branch의 CI를 보여 준다. 확인한 적이 없으면 아무것도 보여 주지 않고, 모르는 것은 통과한 것과 색이 다르다")
    fun showsBaseCi() {
        (1..6).forEach { insert(it, "PR_OPENED", pullRequest = "MERGED", ci = "PASSED") }
        listOf("WATCHING", "PASSED", "FAILED", "FAILED", "UNKNOWN").forEachIndexed { index, status ->
            jdbcClient.sql("update pull_request set after_status = ?, after_since = utc_timestamp(6), after_recovered_at = if(? = 4, utc_timestamp(6), null) where task_id = ?").params(status, index + 1, "tsk_${index + 1}").update()
        }

        val page: Page = client.get("/ui/tasks")
        assertEquals(
            listOf("기준 CI 진행 중", "기준 CI 통과", "기준 CI 실패", "기준 CI 복구됨", "기준 CI 알 수 없음", ""),
            (1..6).map { row(page, it).substringAfter("PR #10$it").substringBefore("기본 에이전트").trim() },
        )
        assertEquals(
            listOf("진행 중" to "running", "통과" to "good", "실패" to "critical", "복구됨" to "plain", "알 수 없음" to "plain"),
            Regex("""tone-(\w+)">기준 CI ([^<]+)<""").findAll(page.html).map { it.groupValues[2] to it.groupValues[1] }.toList().sortedBy { (label, _) -> listOf("진행 중", "통과", "실패", "복구됨", "알 수 없음").indexOf(label) },
        )
        assertTrue("기준 CI 실패" in client.get("/ui/tasks/tsk_3").text)
    }

    @Test
    @DisplayName("충돌한 PR과, 이어진 것의 맨 앞이 멈춰 시작하지 못하는 작업을 알려 준다")
    fun showsStops() {
        insert(1, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        insert(2, "PR_OPENED", pullRequest = "CLOSED")
        jdbcClient.sql("update pull_request set conflicted = true").update()
        insert(3, "QUEUED", after = 2)
        insert(4, "QUEUED", after = 3)
        insert(5, "FAILED")
        insert(6, "QUEUED", after = 5)
        insert(7, "CANCELED")
        insert(8, "QUEUED", after = 7)
        // PR이 열려 있으면 고치다 실패했어도 병합할 수 있다.
        insert(9, "FAILED", pullRequest = "OPEN")
        insert(10, "QUEUED", after = 9)

        val page: Page = client.get("/ui/tasks")
        fun row(issue: Int): String = row(page, issue)
        assertEquals("#1 octo/sample 검토 중 내 차례 PR #101 CI 통과 충돌 기본 에이전트 방금", row(1))
        assertEquals("#2 이 작업 때문에 2개가 시작하지 못합니다 octo/sample 닫힘 내 차례 PR #102 기본 에이전트 방금", row(2))
        assertEquals("#3 선행 작업(#2)의 PR이 닫혔습니다. 그대로 두면 시작하지 않습니다. octo/sample 대기 중 선행 작업 차례 기본 에이전트 방금", row(3))
        assertEquals("#4 선행 작업(#2)의 PR이 닫혔습니다. 그대로 두면 시작하지 않습니다. octo/sample 대기 중 선행 작업 차례 기본 에이전트 방금", row(4))
        assertEquals("#6 선행 작업(#5)이 실패했습니다. 그대로 두면 시작하지 않습니다. octo/sample 대기 중 선행 작업 차례 기본 에이전트 방금", row(6))
        assertEquals("#8 선행 작업(#7)을 취소했습니다. 그대로 두면 시작하지 않습니다. octo/sample 대기 중 선행 작업 차례 기본 에이전트 방금", row(8))
        assertEquals("#10 선행 작업(#9)이 끝나면 시작합니다 octo/sample 대기 중 선행 작업 차례 기본 에이전트 방금", row(10))
    }

    @Test
    @DisplayName("마지막으로 바뀐 것부터 50개씩 나눠 보여 준다")
    fun pages() {
        (1..101).forEach { insert(it, "FAILED", secondsAgo = it) }

        val first: Page = client.get("/ui/tasks?stage=FAILED")
        assertEquals((1..50).toList(), issues(first))
        val second: Page = client.get(first.href("next"))
        assertEquals((51..100).toList(), issues(second))
        val third: Page = client.get(second.href("next"))
        assertEquals(listOf(101), issues(third))
        assertFalse("id=\"next\"" in third.html)
        assertEquals((51..100).toList(), issues(client.get(third.href("previous"))))
        assertFalse("id=\"previous\"" in client.get("/ui/tasks?page=-3").html)
        // 돌아온 사이에 줄어 없는 쪽이면 첫 쪽이다. 해당하는 작업이 없다고 하지 않는다.
        assertEquals((1..50).toList(), issues(client.get("/ui/tasks?stage=FAILED&page=4")))
        assertEquals((1..50).toList(), issues(client.get("/ui/tasks?page=2147483647")))
        assertTrue("해당하는 작업이 없습니다" in client.get("/ui/tasks?stage=RUNNING&page=2").text)
    }

    @Test
    @DisplayName("처음 주소를 열면 작업 현황으로 가고, 화면의 파일이 있다")
    fun opensHome() {
        val home: Page = client.get("/")
        assertEquals("302 /ui/tasks", "${home.response.statusCode()} ${home.response.headers().firstValue("Location").orElse("")}")
        listOf("/ui/style.css", "/ui/refresh.js", "/ui/icon.svg", "/ui/icons.svg", "/ui/land.svg").forEach { assertEquals(200, client.get(it).response.statusCode(), it) }
        assertTrue(client.get("/ui/tasks").html.startsWith("<!DOCTYPE html>"))
    }

    // 표에서 그 이슈의 줄.
    @Test
    @DisplayName("프로젝트가 없는 서버에서도 멈춘 앞의 작업은 할 일 한 건이고, 기다리는 작업을 한 번에 취소한다")
    fun cancelsBlockedWithoutProject() {
        insert(1, "CANCELED")
        insert(2, "QUEUED", after = 1)
        insert(3, "QUEUED", after = 2)
        val inbox: Page = client.get("/ui/inbox")
        assertEquals("할 일 1", inbox.menu.first().first)
        assertTrue("이 작업 때문에 2개가 시작하지 못합니다" in inbox.line("#1 "), inbox.text)
        assertFalse("tsk_1-reassign" in inbox.html)
        assertEquals(302, client.send(PageForm(inbox, "tsk_1-cancel-blocked").request(port)).response.statusCode())
        assertEquals(3, jdbcClient.sql("select count(*) from task where status = 'CANCELED'").query(Int::class.java).single())
        assertEquals("할 일", client.get("/ui/inbox").menu.first().first)
    }

    private fun row(page: Page, issue: Int): String = page.lines.single { it.startsWith("#$issue ") }

    private fun issues(page: Page): List<Int> = page.lines.mapNotNull { Regex("^#(\\d+) ").find(it)?.groupValues?.get(1)?.toInt() }

    // id와 PR의 번호는 이슈의 번호에서 만든다.
    private fun insert(
        issue: Int, status: String, repo: String = "octo/sample", pullRequest: String? = null, ci: String? = null, after: Int? = null,
        failureReason: String? = null, fixNumber: Int = 0, secondsAgo: Int = 0,
    ) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, scope, base_branch, status, failure_reason, fix_number, created_at, updated_at) " +
                "select :id, :repo, :issue, '', 'develop', :status, :reason, :fix, now6, now6 from (select utc_timestamp(6) - interval :ago second as now6) t",
        ).param("id", "tsk_$issue").param("repo", repo).param("issue", issue).param("status", status)
            .param("reason", failureReason).param("fix", fixNumber).param("ago", secondsAgo).update()
        if (after != null) jdbcClient.sql("insert into task_prior (task_id, prior_id) values (?, ?)").params("tsk_$issue", "tsk_$after").update()
        if (pullRequest != null) {
            jdbcClient.sql(
                "insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at, ended_at) " +
                    "values (:id, :number, :state, :ci, 0, utc_timestamp(6), if(:state = 'OPEN', null, utc_timestamp(6)))",
            ).param("id", "tsk_$issue").param("number", 100 + issue).param("state", pullRequest).param("ci", ci).update()
        }
    }
}
