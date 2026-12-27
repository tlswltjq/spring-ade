package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.Project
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
import org.springframework.web.util.HtmlUtils

// 작업 상세 화면의 Evidence. 누가 무엇을 확인했는지 보인다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TaskEvidencePageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val projects: TestProjects,
) {
    private val client = PageClient(port)

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("task_attempt_check", "task_attempt", "auto_merge", "pull_request", "task_fix", "task").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @Test
    @DisplayName("검증이 통과한 것, 실패한 것, 파일만 본 것, 맞는 것이 없는 것, 정해 두지 않은 것, 기록이 없는 것이 서로 다르게 보인다")
    fun tellsChecksApart() {
        insert("PR_OPENED")
        pullRequest()
        attempt("att_1", 1)

        assertEquals("Unknown 검증했는지 알 수 없습니다. 기록을 남기기 전의 작업입니다.", row("checks"))

        // 기록을 남기기 전에는 통과한 것만 저장했다.
        checks("att_1", "auth" to "./gradlew unitTest")
        assertEquals("Passed 1개를 실행해 모두 통과했습니다. Commands (1) ./gradlew unitTest auth Passed", row("checks"))

        verified("att_1", changed = 4)
        assertEquals("Passed 방금 1개를 실행해 모두 통과했습니다. 바뀐 파일은 4개입니다. Commands (1) ./gradlew unitTest auth Passed", row("checks"))

        checks("att_1", "." to "test -f README.md", "docs" to "ls")
        assertTrue(row("checks").startsWith("Files only 방금 2개를 실행해 모두 통과했습니다. 바뀐 파일은 4개입니다. 파일이 있는지만 봅니다. 코드를 실행해 보지는 않았습니다. Commands"))
        checks("att_1", "." to "test -f README.md", "auth" to "make")
        assertTrue(row("checks").startsWith("Passed 방금 2개를 실행해 모두 통과했습니다. 바뀐 파일은 4개입니다. test -f README.md: 파일이 있는지만 봅니다. Commands"))

        checks("att_1", "auth" to "make", outcome = "SKIPPED")
        assertEquals("Not run 방금 검증을 실행할 폴더가 지워져 하나도 실행하지 않았습니다. 바뀐 파일은 4개입니다. Commands (1) make auth Skipped: folder deleted", row("checks"))

        checks("att_1")
        verified("att_1", changed = 4, skip = "NO_MATCH")
        assertEquals("Not run 방금 바뀐 파일 4개에 맞는 검증 명령이 없어 하나도 실행하지 않았습니다.", row("checks"))
        // 시도에도 같은 것이 보인다.
        assertTrue("Checks\nNot run 바뀐 파일 4개에 맞는 검증 명령이 없어 하나도 실행하지 않았습니다." in page().text)
        verified("att_1", changed = 4, skip = "NONE_CONFIGURED")
        assertEquals("Not run 방금 프로젝트에 검증 명령이 없어 하나도 실행하지 않았습니다. 바뀐 파일은 4개입니다.", row("checks"))
    }

    @Test
    @DisplayName("검증이 실패했으면 무엇이 실패했고 무엇을 실행하지 않았는지 보인다. 끝까지 실행하지 못한 것은 실패와 다르다")
    fun showsFailedCheck() {
        insert("FAILED")
        attempt("att_1", 1)
        jdbcClient.sql("update task_attempt set rejected = true, check_failure = '출력'").update()
        assertEquals("Failed 검증을 통과하지 못했습니다. 이유는 Attempts에 있습니다.", row("checks"))

        verified("att_1", changed = 2)
        jdbcClient.sql("insert into task_attempt_check values ('att_1', 0, 'a', 'make', 'PASSED', null), ('att_1', 1, 'b', 'make', 'FAILED', 'exit 1'), ('att_1', 2, 'c', 'make', 'NOT_RUN', null)").update()
        assertEquals(
            "Failed 방금 검증 3개 가운데 하나가 실패했습니다. 1개는 실행하지 않았습니다. 바뀐 파일은 2개입니다. Commands (3) make a Passed make b Failed: exit 1 make c Not run",
            row("checks"),
        )
        listOf("ci", "review", "merge", "after").forEach { assertTrue(row(it).startsWith("Not yet "), it) }

        jdbcClient.sql("update task_attempt set rejected = false, check_failure = null").update()
        jdbcClient.sql("update task_attempt_check set outcome = 'PASSED', reason = null where outcome = 'FAILED'").update()
        assertTrue(row("checks").startsWith("Not finished 방금 검증 3개를 끝까지 실행하지 못했습니다. 1개는 실행하지 않았습니다."))
    }

    @Test
    @DisplayName("agent의 말은 ADE가 확인한 것과 따로 보이고, 테스트를 하지 못했다고 적었어도 ADE의 검증과 어긋나 보이지 않는다")
    fun separatesClaimFromCheck() {
        insert("PR_OPENED")
        pullRequest(personCommits = 2)
        attempt("att_1", 1, response = "Docker가 없어 테스트를 실행하지 못했습니다.")
        verified("att_1", changed = 1)
        checks("att_1", "." to "./gradlew test")

        assertEquals(
            "Reported 59분 전 agent가 스스로 적은 말이고, ADE가 확인한 것이 아닙니다. 테스트에 대해 무엇이라고 적었든, 아래의 검증은 ADE가 따로 실행한 것입니다. Final response (attempt 1)",
            row("agent"),
        )
        assertEquals("#attempt-1-response", page().href("evidence-agent-link"))
        assertTrue("사람이 더한 commit 2개는 보지 않았습니다." in row("checks"))
        assertTrue("검증과 CI가 통과해도 이슈의 요구를 모두 채웠다는 뜻은 아닙니다." in page().text)
        assertEquals("Passed PR의 마지막 commit(c1)의 CI가 통과했습니다.", row("ci"))
        assertEquals("No record ADE의 리뷰 기록이 없습니다. GitHub에서 사람이 한 리뷰는 여기에 나오지 않습니다.", row("review"))
    }

    @Test
    @DisplayName("PR에 들어 있는 것을 만든 시도의 검증을 보인다. PR에 더하지 못한 고치기와 병합 전 리뷰의 것은 아니다")
    fun choosesPushedAttempt() {
        insert("PR_OPENED", fix = 3)
        pullRequest(personCommits = 1)
        attempt("att_1", 1)
        verified("att_1", changed = 9)
        checks("att_1", "." to "make first")
        fix(1, "CI", result = "PUSHED")
        attempt("att_2", 2, fix = 1)
        verified("att_2", changed = 1)
        checks("att_2", "." to "make second")
        assertTrue("make second" in row("checks"))
        assertTrue("PR을 고친 시도라 그때 바뀐 파일로 고른 검증입니다." in row("checks"))
        assertTrue("사람이 더한 commit이 1개 있습니다. 이 검증 뒤에 더한 것은 보지 않았습니다." in row("checks"))

        fix(2, "CI", result = "NO_CHANGES")
        attempt("att_3", 3, fix = 2)
        verified("att_3", changed = 0, skip = "NO_CHANGES")
        fix(3, "MERGE_REVIEW", result = "APPROVED", report = "좋다")
        attempt("att_4", 4, fix = 3)
        assertTrue("make second" in row("checks"))
        assertTrue("그 뒤의 고치기는 PR에 더하지 않았습니다." in row("checks"))
        // 리뷰한 시도에는 검증이 없다.
        assertEquals(3, page().lines.count { it == "Checks" })
    }

    @Test
    @DisplayName("리뷰가 본 commit이 PR의 마지막 commit과 다르면 앞의 commit을 본 리뷰라고 한다")
    fun showsStaleReview() {
        insert("PR_OPENED", fix = 1)
        pullRequest()
        attempt("att_1", 1)
        fix(1, "MERGE_REVIEW", result = "APPROVED", report = "<b>좋다</b>")
        assertEquals("Approved 방금 병합해도 된다고 보았습니다. 리뷰한 에이전트: reviewer Report <b>좋다</b>", row("review"))

        jdbcClient.sql("update pull_request set head_commit = 'c2'").update()
        assertEquals("Outdated 방금 앞의 commit(c1)을 본 리뷰입니다. 그 뒤에 바뀐 것은 보지 않았습니다. 그때는 병합해도 된다고 보았습니다. 리뷰한 에이전트: reviewer Report <b>좋다</b>", row("review"))

        jdbcClient.sql("update pull_request set head_commit = 'c1'").update()
        jdbcClient.sql("update task_fix set result = 'HELD'").update()
        autoMerge("HELD", reason = "리뷰가 `넘겼다`")
        assertTrue(row("review").startsWith("Handed to you 방금 병합해도 된다고 하지 않고 사람에게 넘겼습니다. 리뷰한 에이전트: reviewer 사람에게 넘긴 이유: 리뷰가 넘겼다"))
    }

    @Test
    @DisplayName("누가 병합했는지와, 병합한 뒤의 CI를 보았는지 보인다")
    fun showsMerge() {
        insert("PR_OPENED")
        pullRequest()
        attempt("att_1", 1)
        assertEquals("Not yet 아직 병합하지 않았습니다.", row("merge"))

        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6)").update()
        assertEquals("Merged on GitHub 방금 ADE가 아니라 사람이 GitHub에서 병합했습니다.", row("merge"))
        assertEquals("Not checked ADE가 병합하지 않은 PR이라 병합한 뒤의 CI는 보지 않았습니다.", row("after"))
        assertTrue("PR이 끝나기 전에 마지막으로 읽은 것입니다." in row("ci"))

        autoMerge("MERGED", after = "FAILED", revert = "https://github.com/octo/sample/pull/9")
        assertEquals("Merged by ADE 방금 프로젝트의 자동 병합 규칙에 따라 ADE가 병합했습니다. 사람의 승인은 기다리지 않았습니다.", row("merge"))
        assertEquals("Failed 병합한 commit에서 기준 branch의 CI가 실패했습니다. Revert PR #9", row("after"))
        listOf("PASSED" to "Passed", "WATCHING" to "Watching", "UNKNOWN" to "Unknown").forEach { (after: String, label: String) ->
            jdbcClient.sql("update auto_merge set after_status = ?, revert_url = null").param(after).update()
            assertTrue(row("after").startsWith("$label "), label)
        }

        jdbcClient.sql("delete from auto_merge").update()
        jdbcClient.sql("update pull_request set state = 'CLOSED'").update()
        assertEquals("Closed 방금 병합하지 않고 PR을 닫았습니다.", row("merge"))
        assertFalse("id=\"evidence-after\"" in page().html)
    }

    @Test
    @DisplayName("바뀐 것이 없으면 agent의 말과 검증까지만 보인다. 실행한 적이 없거나 Goal을 나누는 작업이면 아무것도 보이지 않는다")
    fun hidesWhatDoesNotApply() {
        insert("NO_CHANGES")
        assertFalse("Evidence" in page().text)

        attempt("att_1", 1)
        verified("att_1", changed = 0, skip = "NO_CHANGES")
        assertEquals("Not run 방금 바뀐 파일이 없어 실행한 검증이 없습니다.", row("checks"))
        assertEquals(listOf("agent", "checks"), Regex("<li id=\"evidence-([a-z]+)\"").findAll(page().html).map { it.groupValues[1] }.toList())

        jdbcClient.sql("update task set kind = 'PLAN'").update()
        assertFalse("Evidence" in page().text)
        assertFalse("Checks" in page().lines)
    }

    private fun page(): Page = client.get("/ui/tasks/tsk_1").also { assertEquals(200, it.response.statusCode()) }

    // Evidence의 한 줄. 이름은 뺀다.
    private fun row(key: String): String {
        val html: String = page().html.substringAfter("<li id=\"evidence-$key\"", "").also { check(it.isNotEmpty()) { "$key 줄이 없습니다." } }.substringAfter("</h3>")
        // 줄 안에 목록이 또 있다.
        return HtmlUtils.htmlUnescape(html.split("<li id=\"evidence-", "</ol>").first().replace(Regex("<[^>]*>"), " ")).trim().replace(Regex("\\s+"), " ")
    }

    private fun insert(status: String, fix: Int = 0) {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, fix_number, created_at, updated_at) values ('tsk_1', 'octo/sample', 1, '', 'kotlin-backend', 'develop', ?, ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(status, fix).update()
    }

    private fun attempt(id: String, number: Int, fix: Int = 0, response: String = "고쳤다") {
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, fix_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at, final_response, usage_complete) " +
                "values (?, 'tsk_1', ?, ?, 'SUCCEEDED', 'kotlin-backend', 'CLAUDE_CLI', 'm1', 'claude-main', 'SUBSCRIPTION', utc_timestamp(6) - interval 60 minute, utc_timestamp(6) - interval 59 minute, ?, true)",
        ).params(id, number, fix, response).update()
    }

    private fun verified(attempt: String, changed: Int, skip: String? = null) {
        jdbcClient.sql("update task_attempt set verified_at = utc_timestamp(6), changed_files = :changed, check_skip = :skip where id = :id").param("changed", changed).param("skip", skip).param("id", attempt).update()
    }

    // 앞의 것을 대신한다.
    private fun checks(attempt: String, vararg checks: Pair<String, String>, outcome: String = "PASSED") {
        jdbcClient.sql("delete from task_attempt_check where attempt_id = ?").param(attempt).update()
        checks.forEachIndexed { index, (directory: String, command: String) ->
            jdbcClient.sql("insert into task_attempt_check (attempt_id, check_order, directory, command, outcome) values (?, ?, ?, ?, ?)").params(attempt, index, directory, command, outcome).update()
        }
    }

    private fun pullRequest(personCommits: Int = 0) {
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, ci_status, person_commits, opened_at) values ('tsk_1', 7, 'OPEN', 'c1', 'PASSED', ?, utc_timestamp(6))").param(personCommits).update()
    }

    private fun fix(number: Int, kind: String, result: String, report: String? = null) {
        jdbcClient.sql(
            "insert into task_fix (task_id, fix_number, kind, head_commit, failed_jobs, failure_log, reviewer, report, created_at, result, finished_at) " +
                "values ('tsk_1', :number, :kind, if(:kind = 'CI', concat('f', :number), 'c1'), if(:kind = 'CI', 'build', null), if(:kind = 'CI', 'log', null), if(:kind = 'CI', null, 'reviewer'), :report, utc_timestamp(6), :result, utc_timestamp(6))",
        ).param("number", number).param("kind", kind).param("report", report).param("result", result).update()
    }

    // 자동 병합의 기록은 규칙을 켠 프로젝트의 것만 읽는다.
    private fun autoMerge(status: String, reason: String? = null, after: String? = null, revert: String? = null) {
        val project: Project = projects.create(projects.viewer(), name = "octo/sample-$status".lowercase())
        jdbcClient.sql("insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, true, 'reviewer', 'MERGE', 10, 300, '', 1, utc_timestamp(6))").param(project.id.value).update()
        jdbcClient.sql("update task set project_id = ?").param(project.id.value).update()
        jdbcClient.sql(
            "insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at, merge_commit, after_status, revert_url) values ('tsk_1', :status, 'c1', utc_timestamp(6), :reason, 1, utc_timestamp(6), if(:after is null, null, 'm1'), :after, :revert)",
        ).param("status", status).param("reason", reason).param("after", after).param("revert", revert).update()
    }
}
