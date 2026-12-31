package com.ade.api.ui

import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.AutoMergeState
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import com.ade.testAgent
import com.ade.testAnalyst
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

// 할 일의 화면. form은 화면에 있는 칸만 모아 보낸다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class InboxPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val client = PageClient(port)
    private lateinit var viewer: Viewer
    private lateinit var project: Project

    @AfterEach
    fun clean() {
        listOf("inquiry", "reply", "analysis_question", "analysis_proposal", "analysis", "pull_request", "auto_merge", "project_auto_merge", "task_prior", "task", "goal", "issue_title").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        clean()
        // 같은 DB를 쓰는 다른 테스트가 기본 에이전트를 지웠을 수 있다.
        registerAgent.execute(testAgent())
        viewer = projects.viewer()
        login.viewer = viewer
        project = projects.create(viewer)
    }

    @Test
    @DisplayName("사람이 해야 다음으로 가는 것만 묶어서 오래 기다린 것부터 보여 주고, 메뉴에 그 수를 적는다")
    fun gathersWhatWaitsForPerson() {
        val empty: Page = client.get("/ui/inbox")
        assertTrue("할 일이 없습니다" in empty.text)
        assertTrue("할 일" to true in empty.menu, "${empty.menu}")

        // 할 일이 아닌 것. 스스로 이어지거나 이미 끝났거나, 다른 사람의 것이거나, 보관했거나, 옮기지 않은 옛 기록이다.
        listOf("QUEUED", "RUNNING", "PUSHED", "NO_CHANGES", "CANCELED").forEachIndexed { index, status -> insert(100 + index, status) }
        insert(110, "PR_OPENED", pullRequest = "MERGED")
        insert(111, "FAILED", pullRequest = "MERGED")
        insert(112, "PR_OPENED", pullRequest = "OPEN", ci = "RUNNING")
        insert(113, "QUEUED", after = insert(114, "RUNNING"))
        insert(115, "FAILED", project = projects.create(projects.viewer()))
        insert(116, "FAILED", project = projects.create(viewer, ProjectState.ARCHIVED))
        insert(117, "PR_OPENED", pullRequest = "OPEN", project = projects.create(viewer, ProjectState.PAUSED))
        jdbcClient.sql("update task set project_id = null, revision_id = null where id = ?").param(insert(118, "FAILED")).update()
        // 실패한 뒤 같은 일을 새로 맡겼다.
        insert(119, "FAILED")
        insert(119, "RUNNING")
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text, client.get("/ui/inbox").text)
        clean()

        val asked: String = insert(1, "ASKED")
        inquiry(asked, 1, "무엇으로 할까요?")
        registerAgent.execute(testAnalyst())
        analysis("ana_1", issue = 2, minutesAgo = 5)
        analysis("ana_2", issue = 3, minutesAgo = 50)
        insert(4, "FAILED", minutesAgo = 10, failure = "<b>검증</b>에 실패")
        val canceled: String = insert(5, "CANCELED", minutesAgo = 20)
        insert(6, "QUEUED", minutesAgo = 20, after = canceled)
        // 고치다 실패했거나 취소했어도 PR은 열려 있다.
        insert(7, "FAILED", pullRequest = "OPEN", minutesAgo = 1)
        insert(8, "CANCELED", pullRequest = "OPEN", ci = "PASSED")
        insert(9, "PR_OPENED", pullRequest = "OPEN", ci = "FAILED")
        val blocked: Project = projects.create(viewer, ProjectState.BLOCKED)
        jdbcClient.sql("update project set blocked_reason = 'App의 설치가 지워졌습니다.' where id = ?").param(blocked.id.value).update()

        val page: Page = client.get("/ui/inbox")
        assertEquals(200, page.response.statusCode())
        assertTrue("Q" in page.text && "무엇으로 할까요?" in page.text)
        assertEquals(listOf("질문 1", "분석 2", "멈춘 일 4", "PR 2"), groups(page))
        assertEquals(listOf("#3", "#2", blocked.repository.name.substringAfter('/'), "#5", "#4", "#7", "#8", "#9"), rows(page).map { it.substringBefore(' ') })
        // 할 일은 멈춘 작업에 있다. 그것을 기다리는 작업은 따로 세지 않는다.
        assertTrue("이 작업 때문에 1개가 시작하지 못합니다" in page.line("#5 ") && "취소한 지 20분" in page.line("#5 "), page.text)
        assertTrue("<b>검증</b>에 실패" in page.line("#4 "))
        assertFalse("<b>" in page.html)
        assertTrue("App의 설치가 지워졌습니다. " in page.text)
        assertTrue("할 일 9" to true in page.menu, "${page.menu}")
        assertTrue("할 일 9" to false in client.get("/ui/projects").menu)
    }

    @Test
    @DisplayName("PR을 리뷰하는 프로젝트의 PR은 사람에게 넘긴 것만 이유와 함께 보여 준다. 멈춘 자동 병합은 다시 맡기거나 그대로 두기로 할 때까지 남는다")
    fun showsPullRequestsHandedOver() {
        val waiting: String = insert(1, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        val held: String = insert(2, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        insert(3, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        jdbcClient.sql("insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', 'merge-reviewer', 'SQUASH', 10, 300, '', 1, now(6))").param(project.id.value).update()
        listOf(waiting to "WAITING", held to "HELD").forEach { (task, status) ->
            jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, ?, 'c', now(6), '변경된 파일이 `10개`를 초과합니다.', 1, now(6))").params(task, status).update()
        }
        val page: Page = client.get("/ui/inbox")
        assertEquals(1, rows(page).size)
        assertTrue("직접 확인해 주세요: 변경된 파일이 10개를 초과합니다." in page.line("#2 "), page.line("#2 "))
        assertEquals("https://github.com/${project.repository.name}/pull/1002", page.href("$held-pr"))

        // 서버가 병합을 멈춰도 판정은 이어 간다. 아직 판정하지 않은 PR은 사람의 차례가 아니다.
        jdbcClient.sql("update project_auto_merge set mode = 'REVIEW', halted_reason = 'PR #8 병합 뒤 기준 브랜치의 CI가 실패했습니다.' where project_id = ?").param(project.id.value).update()
        val halted: Page = client.get("/ui/inbox")
        assertEquals(2, rows(halted).size)
        assertTrue("PR #8 병합 뒤 기준 브랜치의 CI가 실패했습니다." in halted.text)
        val rules: String = halted.href("${project.id.value}-auto_merge_halted-auto-merge")
        assertEquals(rules, click(client.get(rules), "keep-halted"))
        assertEquals(1, rows(client.get("/ui/inbox")).size)
        assertFalse("자동 병합을 멈췄습니다." in client.get(rules).text)

        // 리뷰하지 않으면 모든 PR을 사람이 본다.
        jdbcClient.sql("update project_auto_merge set mode = 'OFF'").update()
        assertEquals(3, rows(client.get("/ui/inbox")).size)
    }

    @Test
    @DisplayName("자동 병합을 켰어도 CI를 더 고치지 않는 PR, 기준 branch가 깨져 멈춘 PR, 오래 읽지 못한 PR은 사람이 볼 것이다")
    fun showsPullRequestsThatStoppedMoving() {
        insert(1, "PR_OPENED", pullRequest = "OPEN", ci = "FAILED")
        val base: String = insert(2, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        val unread: String = insert(3, "PR_OPENED", pullRequest = "OPEN", minutesAgo = 90)
        insert(4, "PR_OPENED", pullRequest = "OPEN")
        val stale: String = insert(5, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED", minutesAgo = 90)
        val fixed: String = insert(6, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        val checking: String = insert(7, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED", minutesAgo = 90)
        // 병합했지만 GitHub가 아직 열린 PR이라고 답했다. 병합하면 이유가 없다.
        val merged: String = insert(8, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED", minutesAgo = 90)
        jdbcClient.sql("update pull_request set opened_at = utc_timestamp(6) - interval 2 hour where task_id in (:ids)").param("ids", listOf(unread, stale, fixed, checking, merged)).update()
        jdbcClient.sql("insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', 'merge-reviewer', 'SQUASH', 10, 300, '', 1, now(6))").param(project.id.value).update()
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, 'ACTIVE', 'c', now(6), ?, 1, now(6))").params(base, AutoMergeState.BASE_FAILED).update()
        listOf(Triple(stale, "WAITING", 70), Triple(fixed, "ACTIVE", 70), Triple(checking, "WAITING", 1), Triple(merged, "MERGED", 90)).forEach { (task, status, ago) ->
            jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, ?, 'c', now(6), ?, 1, utc_timestamp(6) - interval ? minute)")
                .params(listOf(task, status, "앞의 PR을 기다립니다.".takeIf { status != "MERGED" }, ago)).update()
        }
        val page: Page = client.get("/ui/inbox")
        assertEquals(setOf("#1", "#2", "#3", "#5"), rows(page).map { it.substringBefore(' ') }.toSet(), page.text)
        assertTrue(AutoMergeState.BASE_FAILED in page.line("#2 "))
    }

    @Test
    @DisplayName("병합한 뒤 기준 branch의 CI가 깨졌으면 먼저 깨뜨린 PR 하나만 보여 준다. 고쳐졌거나 자동 병합을 멈추며 알린 것은 다시 보여 주지 않는다")
    fun showsBrokenBaseOnce() {
        fun broken(issue: Int, minutesAgo: Int, project: Project = this.project): String = insert(issue, "PR_OPENED", project, pullRequest = "MERGED").also { id ->
            jdbcClient.sql("update pull_request set after_status = 'FAILED', after_since = utc_timestamp(6) - interval ? minute, after_next_check_at = utc_timestamp(6) where task_id = ?").params(minutesAgo, id).update()
        }
        fun shown(): List<String> = rows(client.get("/ui/inbox")).map { it.substringBefore(' ') }.filter { it.startsWith("#") }
        broken(1, minutesAgo = 10)
        val first: String = broken(2, minutesAgo = 20)
        // 다른 프로젝트의 것은 따로 센다. 읽지 않는 프로젝트의 것은 고쳐졌는지 알 수 없어 넣지 않는다.
        broken(3, minutesAgo = 5, projects.create(viewer))
        broken(4, minutesAgo = 5, projects.create(viewer, ProjectState.PAUSED))

        val page: Page = client.get("/ui/inbox")
        assertEquals(listOf("PR 2"), groups(page))
        assertEquals(listOf("#2", "#3"), shown())
        assertTrue("기준 CI 실패" in page.line("#2 ") && "이 PR을 병합한 뒤 main의 CI가 실패했습니다." in page.line("#2 "), page.line("#2 "))
        assertTrue("PR #1002 보기" in page.text)
        assertTrue("할 일 2" to true in page.menu, "${page.menu}")

        // 움직이는 Goal의 것은 넣지 않는다. 뒤에 병합한 것이 그 때문에 가려지지도 않는다.
        jdbcClient.sql(
            "insert into goal (id, project_id, instruction, base_branch, status, round, round_limit, issue_limit, budget_usd, created_by, created_at, updated_at) " +
                "values ('gol_inbox', ?, '목표', 'main', 'ACTIVE', 1, 5, 20, 30, ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(project.id.value, viewer.userId.value).update()
        jdbcClient.sql("update task set goal_id = 'gol_inbox' where id = ?").param(first).update()
        assertEquals(listOf("#1", "#3"), shown())
        jdbcClient.sql("update goal set status = 'DONE', ended_at = utc_timestamp(6)").update()
        assertEquals(listOf("#2", "#3"), shown())

        // 서버가 병합했고, 그래서 자동 병합을 멈췄다.
        jdbcClient.sql("insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at, halted_reason) values (?, 'REVIEW', 'merge-reviewer', 'SQUASH', 10, 300, '', 1, now(6), '실패했습니다.')").param(project.id.value).update()
        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, policy_version, merge_commit, after_status, updated_at) values (?, 'MERGED', 'c', now(6), 1, 'm', 'FAILED', now(6))").param(first).update()
        assertEquals(listOf("#3"), shown())
        assertEquals(listOf("멈춘 일 1", "PR 1"), groups(client.get("/ui/inbox")))

        jdbcClient.sql("update pull_request set after_recovered_at = utc_timestamp(6), after_next_check_at = null").update()
        assertEquals(emptyList<String>(), shown())
    }

    @Test
    @DisplayName("같은 일을 여러 번 맡겼으면 마지막에 멈춘 것만 보여 준다. 옛것을 다시 맡겨 또 실패했으면 그것이다")
    fun showsLastFailureOfSameWork() {
        val old: String = insert(1, "FAILED", minutesAgo = 30)
        val waiting: String = insert(2, "QUEUED", after = old)
        val new: String = insert(1, "CANCELED", minutesAgo = 20)
        // 새 작업이 옛 작업의 일을 가져갔는데, 뒤의 작업은 아직 옛것을 기다린다.
        assertEquals(listOf(old), listOf(old, new, waiting).filter { "id=\"$it\"" in client.get("/ui/inbox").html })
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) where id = ?").param(old).update()
        val retried: Page = client.get("/ui/inbox")
        assertEquals(listOf(old, new, waiting).map { "id=\"$it\"" in retried.html }, listOf(true, false, false), retried.text)
    }

    @Test
    @DisplayName("이슈 전체를 맡긴 것과 나눠 맡긴 것도 서로의 일을 대신한다. 나눈 일이 멈춘 뒤에 맡긴 전체도 멈췄으면 둘 다 남는다")
    fun treatsWholeIssueAndScopesAsSameWork() {
        // 전체가 멈춘 뒤 나눠 맡겼다.
        insert(1, "FAILED", minutesAgo = 30)
        insert(1, "RUNNING", scope = "api")
        // 나눈 일이 멈춘 뒤 전체를 맡겼다.
        insert(2, "FAILED", minutesAgo = 30, scope = "api")
        insert(2, "PR_OPENED", pullRequest = "OPEN", ci = "RUNNING")
        // 나눈 다른 일은 대신하지 않는다.
        insert(3, "FAILED", minutesAgo = 30, scope = "api")
        insert(3, "RUNNING", scope = "web")
        assertEquals(listOf("#3"), rows(client.get("/ui/inbox")).map { it.substringBefore(' ') })
        insert(4, "FAILED", minutesAgo = 20, scope = "api")
        insert(4, "FAILED", minutesAgo = 10)
        // PR을 닫은 것도 멈춘 것이다.
        insert(5, "FAILED", minutesAgo = 5, scope = "api")
        insert(5, "PR_OPENED", pullRequest = "CLOSED")
        assertEquals(listOf("#3", "#4", "#4", "#5"), rows(client.get("/ui/inbox")).map { it.substringBefore(' ') })
    }

    @Test
    @DisplayName("Goal의 작업은 멈춰도 Goal이 다시 하거나 묻으므로 넣지 않는다. Goal이 끝났는데 PR이 열려 있으면 넣는다. Goal의 PR만 스스로 병합하면 다른 PR은 리뷰한 뒤에 사람이 본다")
    fun leavesGoalTasksToGoal() {
        jdbcClient.sql(
            "insert into goal (id, project_id, instruction, base_branch, status, round, round_limit, issue_limit, budget_usd, created_by, created_at, updated_at) " +
                "values ('gol_inbox', ?, '지시', 'main', 'ACTIVE', 1, 5, 20, 20, ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(project.id.value, viewer.userId.value).update()
        val failed: List<String> = listOf(insert(1, "FAILED", failure = "실패"), insert(2, "FAILED", pullRequest = "OPEN", failure = "실패"))
        val opened: String = insert(3, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        jdbcClient.sql("update task set goal_id = 'gol_inbox' where id in (:ids)").param("ids", failed + opened).update()
        jdbcClient.sql(
            "insert into project_auto_merge (project_id, mode, goal_only, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', true, 'merge-reviewer', 'MERGE', 10, 300, '', 1, utc_timestamp(6))",
        ).param(project.id.value).update()
        val other: String = insert(4, "PR_OPENED", pullRequest = "OPEN", ci = "PASSED")
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)

        jdbcClient.sql("insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at) values (?, 'HELD', 'c', now(6), '병합은 직접 진행해야 합니다.', 1, now(6))").param(other).update()
        val active: Page = client.get("/ui/inbox")
        assertEquals(listOf("PR 1"), groups(active), active.text)
        assertTrue(rows(active).single().startsWith("#4 "), active.text)

        jdbcClient.sql("update goal set status = 'STOPPED', ended_at = utc_timestamp(6)").update()
        val ended: Page = client.get("/ui/inbox")
        assertEquals(listOf("멈춘 일 1", "PR 1"), groups(ended), ended.text)
        assertTrue(rows(ended).first().startsWith("#2 "), ended.text)
    }

    @Test
    @DisplayName("이대로 두기는 그 화면에서 본 이유만 지운다. 멈춘 뒤 규칙을 저장해도 멈춘 때는 그대로다")
    fun keepsNewerHaltReason() {
        fun halt(version: Int, reason: String, minutesAgo: Int) {
            jdbcClient.sql(
                "insert into project_auto_merge (project_id, mode, reviewer, halted_reason, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (:id, 'REVIEW', 'merge-reviewer', :reason, 'SQUASH', 10, 300, '', :version, utc_timestamp(6)) " +
                    "on duplicate key update halted_reason = :reason, version = :version",
            ).param("id", project.id.value).param("reason", reason).param("version", version).update()
            jdbcClient.sql("insert into project_audit (action, detail, created_at, project_id) values ('AUTO_MERGE_HALTED', :reason, utc_timestamp(6) - interval :ago minute, :id)")
                .param("reason", reason).param("ago", minutesAgo).param("id", project.id.value).update()
        }
        halt(1, "PR 8 때문에 멈췄습니다.", minutesAgo = 180)
        assertTrue("멈춘 지 3시간" in rows(client.get("/ui/inbox")).single())
        // 되돌리는 PR을 열면 이유의 뒤에 더한다.
        jdbcClient.sql("update project_auto_merge set halted_reason = concat(halted_reason, ' 롤백 PR: #10')").update()
        assertTrue(rows(client.get("/ui/inbox")).single().let { "롤백 PR: #10" in it && "멈춘 지 3시간" in it })
        val rules = "/ui/projects/${project.id.value}/auto-merge"
        val old: Page = client.get(rules)
        halt(3, "PR 9 때문에 멈췄습니다.", minutesAgo = 0)
        assertEquals(rules, click(old, "keep-halted"))
        assertTrue("PR 9 때문에 멈췄습니다." in client.get("/ui/inbox").text)
        assertEquals(rules, click(client.get(rules), "keep-halted"))
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)
    }

    @Test
    @DisplayName("줄의 버튼으로 답하고, 그만두고, 다시 맡기면 할 일로 돌아오고 줄이 사라진다. 그사이 바뀌었으면 이유를 보여 준다")
    fun actsInPlace() {
        val asked: String = insert(1, "ASKED")
        val question: Long = inquiry(asked, 1, "무엇으로 할까요?")
        val retried: String = insert(2, "FAILED")
        val dismissed: String = insert(3, "FAILED", minutesAgo = 10)
        val canceled: String = insert(5, "CANCELED")
        // 뒤의 뒤까지 한꺼번에 취소한다.
        val stuck: String = insert(4, "QUEUED", after = canceled)
        val behind: String = insert(6, "QUEUED", after = stuck)

        assertEquals("/ui/inbox", click(client.get("/ui/inbox"), "inquiry-$question-send", "option" to "1"))
        assertEquals("QUEUED", statusOf(asked))
        val before: Page = client.get("/ui/inbox")
        assertEquals("/ui/inbox", click(before, "$dismissed-dismiss"))
        assertEquals("CANCELED", statusOf(dismissed))
        // 그만둬도 일이 끝난 때는 그대로다. 그 뒤에 끝난 작업보다 나중의 것이 되지 않는다.
        assertEquals(1, jdbcClient.sql("select count(*) from task where id = ? and updated_at < utc_timestamp(6) - interval 9 minute").param(dismissed).query(Int::class.java).single())
        // 두 번 눌러도 된다.
        assertEquals("/ui/inbox", click(before, "$dismissed-dismiss"))
        assertTrue("이 작업 때문에 2개가 시작하지 못합니다" in before.line("#5 "), before.line("#5 "))
        assertEquals("/ui/inbox", click(before, "$canceled-cancel-blocked"))
        assertEquals(listOf("CANCELED", "CANCELED"), listOf(stuck, behind).map { statusOf(it) })
        assertEquals("/ui/inbox", click(before, "$canceled-cancel-blocked"))
        assertEquals("/ui/inbox", click(before, "$retried-retry"))
        assertEquals("QUEUED", statusOf(retried))
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)

        assertEquals("/ui/inbox?error=ADE-086", click(before, "$retried-dismiss"))
        assertTrue("실패한 작업만 그만둘 수 있습니다." in client.get("/ui/inbox?error=ADE-086").text)
        assertFalse("<b>" in client.get("/ui/inbox?error=%3Cb%3E").html)
        // 그만둔 작업은 나중에 다시 맡길 수 있다.
        assertEquals("/ui/tasks/$dismissed", click(client.get("/ui/tasks/$dismissed"), "retry"))
        // 다른 사이트로 보내지 않는다.
        assertEquals("/ui/tasks/$dismissed?error=ADE-006", click(before, "$retried-retry", "back" to "https://evil.example/ui/").replace(retried, dismissed))
    }

    @Test
    @DisplayName("앞의 작업이 바꿀 것이 없는지 확인하지 못한 채 끝났으면 그 작업을 보여 준다. 끝난 것으로 하면 사라진다. 누가 했는지 남긴다")
    fun showsWaitingForUnconfirmed() {
        val prior: String = insert(1, "NO_CHANGES")
        insert(2, "QUEUED", after = prior)
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)
        jdbcClient.sql("update task set no_change_result = 'EXPLAINED', no_change_note = '글로 답했다' where id = ?").param(prior).update()
        val page: Page = client.get("/ui/inbox")
        assertEquals(listOf("멈춘 일 1"), groups(page))
        assertTrue("답변만 작성했습니다." in page.line("#1 ") && "확인 필요" in page.line("#1 ") && "1개가 시작하지 못합니다" in page.line("#1 "), page.text)
        assertEquals("/ui/tasks/$prior", page.href("$prior-confirm").substringBefore('?'))
        assertFalse("$prior-retry" in page.html)
        assertTrue("바꿀 것이 없었는지 확인해 주세요" in client.get("/ui/projects").text)
        // 실패한 작업을 대신 맡았지만 확인하지 못한 것이다. 나중에 끝난 것이 옛 실패를 대신한다.
        insert(1, "FAILED", minutesAgo = 5)
        assertEquals(listOf("멈춘 일 1"), groups(client.get("/ui/inbox")))

        val open: Page = client.get("/ui/tasks/$prior")
        fun move(state: String) = jdbcClient.sql("update project set state = ? where id = ?").params(state, project.id.value).update()
        move("BLOCKED")
        assertFalse("id=\"accept\"" in client.get("/ui/tasks/$prior").html)
        assertEquals("/ui/tasks/$prior?error=ADE-002", click(open, "accept"))
        // 멈춰 둔 프로젝트에서는 할 수 있다.
        move("PAUSED")
        assertEquals("/ui/tasks/$prior", click(client.get("/ui/tasks/$prior"), "accept"))
        assertTrue("방금 완료로 처리했습니다(${viewer.login})." in client.get("/ui/tasks/$prior").text)
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)
    }

    @Test
    @DisplayName("제안 없이 질문만 낸 분석은 답하거나 그만둘 때까지 남는다. 다른 프로젝트의 같은 번호의 이슈와 섞이지 않고, 남의 것과 보관한 것은 없다")
    fun answersAnalysis() {
        registerAgent.execute(testAnalyst())
        val twin: Project = projects.create(viewer)
        val strangers: Project = projects.create(projects.viewer())
        listOf("ana_1" to project, "ana_2" to twin, "ana_3" to strangers, "ana_4" to projects.create(viewer, ProjectState.ARCHIVED)).forEach { (id, owner) -> asking(id, owner) }
        projects.insertTask(strangers, "RUNNING")

        val page: Page = client.get("/ui/inbox")
        assertEquals(listOf("분석 2"), groups(page), page.text)
        assertTrue("답할 질문 1개. 답하면 이어서 분석합니다." in page.text && "답변 필요" in page.text, page.text)
        assertEquals("/ui/analyses/ana_1", page.href("ana_1-answer"))
        assertEquals("/ui/inbox", click(page, "ana_2-dismiss"))
        assertEquals("/ui/inbox", click(page, "ana_2-dismiss"))
        assertEquals(listOf("분석 1"), groups(client.get("/ui/inbox")))

        // 멈춘 프로젝트에는 맡기지 못하지만 답은 남는다.
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val rejected: Page = client.send(PageForm(client.get("/ui/analyses/ana_1"), "continue").request(port, "option-1" to "2"))
        assertEquals(422, rejected.response.statusCode())
        assertTrue("지금은 이 저장소의 분석을 맡길 수 없습니다." in rejected.text && "답: 나" in rejected.text && "다시 분석" in rejected.lines, rejected.text)
        assertTrue("답은 적었지만 아직 다시 분석하지 않았습니다." in client.get("/ui/inbox").text)
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        val next: String = click(rejected, "continue").substringAfterLast('/')
        assertEquals("${project.id.value} ${project.activeRevisionId?.value} 1 QUEUED", jdbcClient.sql("select concat_ws(' ', project_id, revision_id, issue_number, status) from analysis where id = ?").param(next).query(String::class.java).single())
        assertEquals("/ui/inbox?error=ADE-087", click(page, "ana_1-dismiss"))
        assertTrue("할 일이 없습니다" in client.get("/ui/inbox").text)

        // 프로젝트로 옮기지 않은 옛 기록은 볼 수만 있어, 누르면 거절될 버튼을 두지 않는다.
        jdbcClient.sql("update analysis set project_id = null, revision_id = null where id = 'ana_2'").update()
        jdbcClient.sql("update analysis set dismissed_at = null where id = 'ana_2'").update()
        val old: Page = client.get("/ui/analyses/ana_2")
        assertTrue("옛 기록이라 볼 수만 있습니다." in old.text && "id=\"continue\"" !in old.html && "id=\"dismiss\"" !in old.html && "type=\"radio\"" !in old.html, old.text)

        // 남의 것은 없는 것과 같다.
        listOf("answers", "dismiss").forEach { path ->
            val request: HttpRequest.Builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/analyses/ana_3/$path")).POST(HttpRequest.BodyPublishers.noBody())
            assertEquals(404, client.send(request).response.statusCode())
        }
        assertEquals(0, jdbcClient.sql("select count(*) from analysis where dismissed_at is not null").query(Int::class.java).single())
    }

    @Test
    @DisplayName("50개까지만 보여 주고 수는 모두 센다")
    fun limitsRows() {
        (1..52).forEach { insert(it, "FAILED", minutesAgo = 100 - it) }
        val page: Page = client.get("/ui/inbox")
        assertEquals(50, rows(page).size)
        assertTrue(groups(page) == listOf("멈춘 일 52") && "오래 기다린 것부터 50개까지 보입니다." in page.lines, page.text)
        assertTrue(rows(page).first().startsWith("#1 "))
        assertTrue("할 일 52" to true in page.menu)
    }

    private fun insert(issue: Int, status: String, project: Project = this.project, pullRequest: String? = null, ci: String? = null, minutesAgo: Int = 0, after: String? = null, failure: String? = null, scope: String = ""): String {
        val id: String = projects.insertTask(project, status, issue)
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval :ago minute, failure_reason = :failure, scope = :scope where id = :id")
            .param("ago", minutesAgo).param("failure", failure).param("scope", scope).param("id", id).update()
        if (after != null) jdbcClient.sql("insert into task_prior (task_id, prior_id) values (?, ?)").params(id, after).update()
        if (pullRequest != null) {
            jdbcClient.sql("insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at, ended_at) values (:id, :number, :state, :ci, 0, utc_timestamp(6), if(:state = 'OPEN', null, utc_timestamp(6)))")
                .param("id", id).param("number", 1000 + issue).param("state", pullRequest).param("ci", ci).update()
        }
        return id
    }

    private fun inquiry(task: String, issue: Int, question: String): Long {
        jdbcClient.sql(
            "insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, options, status, asked_at) values ('TASK', ?, ?, ?, ?, ?, '[\"이것\", \"저것\"]', 'OPEN', utc_timestamp(6))",
        ).params(task, project.repository.name, project.id.value, issue, question).update()
        return jdbcClient.sql("select max(id) from inquiry").query(Long::class.java).single()
    }

    private fun analysis(id: String, issue: Int, minutesAgo: Int) {
        jdbcClient.sql(
            "insert into analysis (id, repo, project_id, issue_number, agent_name, status, summary, created_at, started_at, finished_at) " +
                "values (:id, :repo, :project, :issue, 'analyst', 'SUCCEEDED', '둘로 나눈다.', now(6), now(6), utc_timestamp(6) - interval :ago minute)",
        ).param("id", id).param("repo", project.repository.name).param("project", project.id.value).param("issue", issue).param("ago", minutesAgo).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values (?, 1, '고친다', '이유', '[]')").param(id).update()
    }

    // 1번 이슈에 제안 없이 질문만 낸 분석.
    private fun asking(id: String, project: Project) {
        jdbcClient.sql(
            "insert into analysis (id, repo, project_id, issue_number, agent_name, status, asks_only, summary, created_at, finished_at) values (?, ?, ?, 1, 'analyst', 'SUCCEEDED', true, '정해야 한다', utc_timestamp(6), utc_timestamp(6))",
        ).params(id, project.repository.name, project.id.value).update()
        jdbcClient.sql("insert into analysis_question (analysis_id, question_number, question, options, recommended, reason) values (?, 1, '무엇으로', '[\"가\",\"나\"]', 1, '이유')").param(id).update()
    }

    private fun statusOf(task: String): String? = jdbcClient.sql("select status from task where id = ?").param(task).query(String::class.java).single()

    // 묶음의 이름과 수.
    private fun groups(page: Page): List<String> = page.lines.zipWithNext().filter { it.first in listOf("질문", "분석", "멈춘 일", "PR") }.map { "${it.first} ${it.second}" }

    // 표의 줄. 모두 언제부터인지가 있다.
    private fun rows(page: Page): List<String> = page.lines.filter { Regex("(#|repo-)\\d+ .* 지 (\\d+(분|시간|일)|1분 미만) .*").matches(it) }

    // 버튼을 누르고 옮겨 갈 곳을 돌려준다.
    private fun click(page: Page, button: String, vararg changes: Pair<String, String>): String = client.send(PageForm(page, button).request(port, *changes)).response.let {
        assertEquals(302, it.statusCode(), it.body())
        it.headers().firstValue("Location").orElseThrow().substringAfter("http://127.0.0.1:$port")
    }
}
