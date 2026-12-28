package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.FixResult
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
        listOf("task_attempt_check", "task_attempt", "auto_merge", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @Test
    @DisplayName("검증이 통과한 것, 실패한 것, 파일만 본 것, 맞는 것이 없는 것, 정해 두지 않은 것, 기록이 없는 것이 서로 다르게 보인다")
    fun tellsChecksApart() {
        insert("PR_OPENED")
        pullRequest()
        attempt("att_1", 1)

        assertEquals("알 수 없음 검증한 기록이 없어 알 수 없습니다.", row("checks"))

        // 기록을 남기기 전에는 통과한 것만 저장했다.
        checks("att_1", "auth" to "./gradlew unitTest")
        assertEquals("통과 1개를 실행해 모두 통과했습니다. 명령 1개 ./gradlew unitTest auth 통과", row("checks"))

        verified("att_1", changed = 4)
        assertEquals("통과 방금 1개를 실행해 모두 통과했습니다. 바뀐 파일은 4개입니다. 명령 1개 ./gradlew unitTest auth 통과", row("checks"))

        checks("att_1", "." to "test -f README.md", "docs" to "ls")
        assertTrue(row("checks").startsWith("파일만 확인 방금 2개를 실행해 모두 통과했습니다. 바뀐 파일은 4개입니다. 파일만 봅니다. 코드를 실행해 보지는 않았습니다. 명령 2개"))
        checks("att_1", "." to "test -f README.md", "auth" to "make")
        assertTrue(row("checks").startsWith("통과 방금 2개를 실행해 모두 통과했습니다. 바뀐 파일은 4개입니다. test -f README.md: 파일만 봅니다. 명령 2개"))

        checks("att_1", "auth" to "make", outcome = "SKIPPED")
        assertEquals("실행 안 함 방금 검증을 실행할 폴더가 지워져 하나도 실행하지 않았습니다. 바뀐 파일은 4개입니다. 명령 1개 make auth 건너뜀: 폴더가 지워짐", row("checks"))

        checks("att_1")
        verified("att_1", changed = 4, skip = "NO_MATCH")
        assertEquals("실행 안 함 방금 바뀐 파일 4개에 맞는 검증 명령이 없어 하나도 실행하지 않았습니다.", row("checks"))
        // 시도에도 같은 것이 보인다.
        assertTrue("검증\n실행 안 함 바뀐 파일 4개에 맞는 검증 명령이 없어 하나도 실행하지 않았습니다." in page().text)
        verified("att_1", changed = 4, skip = "NONE_CONFIGURED")
        assertEquals("실행 안 함 방금 프로젝트에 검증 명령이 없어 하나도 실행하지 않았습니다. 바뀐 파일은 4개입니다.", row("checks"))
    }

    @Test
    @DisplayName("검증이 실패했으면 무엇이 실패했고 무엇을 실행하지 않았는지 보인다. 끝까지 실행하지 못한 것은 실패와 다르다")
    fun showsFailedCheck() {
        insert("FAILED")
        attempt("att_1", 1)
        jdbcClient.sql("update task_attempt set rejected = true, check_failure = '출력'").update()
        assertEquals("실패 검증을 통과하지 못했습니다. 이유는 실행 기록에 있습니다.", row("checks"))

        verified("att_1", changed = 2)
        jdbcClient.sql("insert into task_attempt_check (attempt_id, check_order, directory, command, outcome, reason) values ('att_1', 0, 'a', 'make', 'PASSED', null), ('att_1', 1, 'b', 'make', 'FAILED', 'exit 1'), ('att_1', 2, 'c', 'make', 'NOT_RUN', null)").update()
        assertEquals(
            "실패 방금 검증 3개 가운데 하나가 실패했습니다. 1개는 실행하지 않았습니다. 바뀐 파일은 2개입니다. 명령 3개 make a 통과 make b 실패: exit 1 make c 실행 안 함",
            row("checks"),
        )
        listOf("ci", "review", "merge", "after").forEach { assertTrue(row(it).startsWith("아직 "), it) }

        jdbcClient.sql("update task_attempt set rejected = false, check_failure = null").update()
        jdbcClient.sql("update task_attempt_check set outcome = 'PASSED', reason = null where outcome = 'FAILED'").update()
        assertTrue(row("checks").startsWith("끝나지 않음 방금 검증 3개를 끝까지 실행하지 못했습니다. 1개는 실행하지 않았습니다."))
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
            "보고함 59분 전 에이전트가 스스로 적은 말이고, ADE가 확인한 것이 아닙니다. 테스트에 대해 무엇이라고 적었든, 아래의 검증은 ADE가 따로 실행한 것입니다. 마지막 말 보기(1번째 실행)",
            row("agent"),
        )
        assertEquals("#attempt-1-response", page().href("evidence-agent-link"))
        assertTrue("사람이 더한 커밋 2개는 보지 않았습니다." in row("checks"))
        assertTrue("검증과 CI가 통과해도 이슈의 요구를 모두 채웠다는 뜻은 아닙니다." in page().text)
        assertEquals("통과 PR의 마지막 커밋(c1)의 CI가 통과했습니다.", row("ci"))
        assertEquals("기록 없음 ADE의 리뷰 기록이 없습니다. GitHub에서 사람이 한 리뷰는 여기에 나오지 않습니다.", row("review"))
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
        assertTrue("사람이 더한 커밋이 1개 있습니다. 이 검증 뒤에 더한 것은 보지 않았습니다." in row("checks"))

        assertTrue(row("checks").startsWith("통과 "), row("checks"))

        // 처음 만든 것을 검증하지 않았으면 PR 전체가 통과한 것이 아니다.
        checks("att_1")
        verified("att_1", changed = 9, skip = "NO_MATCH")
        assertTrue(row("checks").startsWith("일부만 통과 ") && "PR에는 검증을 통과했다고 할 수 없는 것도 들어 있습니다: 1번째 실행(실행 안 함)" in row("checks"), row("checks"))

        fix(2, "CI", result = "NO_CHANGES")
        attempt("att_3", 3, fix = 2)
        verified("att_3", changed = 0, skip = "NO_CHANGES")
        fix(3, "MERGE_REVIEW", result = "APPROVED", report = "좋다")
        attempt("att_4", 4, fix = 3)
        assertTrue("make second" in row("checks"))
        assertTrue("그 뒤의 고치기는 PR에 더했다는 기록이 없습니다." in row("checks"))
        // 리뷰하려고 새로 실행한 검증이 있을 때만 그 시도에 보인다. PR의 근거로는 세지 않는다.
        assertEquals(3, page().lines.count { it == "검증" })
        verified("att_4", changed = 1)
        checks("att_4", "." to "make review")
        assertEquals(4, page().lines.count { it == "검증" })
        assertTrue("make review" in page().text && "make review" !in row("checks"))
    }

    @Test
    @DisplayName("리뷰가 본 commit이 PR의 마지막 commit과 다르면 앞의 commit을 본 리뷰라고 한다")
    fun showsStaleReview() {
        insert("PR_OPENED", fix = 1)
        pullRequest()
        attempt("att_1", 1)
        fix(1, "MERGE_REVIEW", result = "APPROVED", report = "<b>좋다</b>")
        assertEquals("승인 방금 병합해도 된다고 보았습니다. 리뷰한 에이전트: reviewer 리뷰한 글 <b>좋다</b> 원문 <b>좋다</b>", row("review"))

        jdbcClient.sql("update pull_request set head_commit = 'c2'").update()
        assertEquals("지난 커밋 방금 앞의 커밋(c1)을 본 리뷰입니다. 그 뒤에 바뀐 것은 보지 않았습니다. 그때는 병합해도 된다고 보았습니다. 리뷰한 에이전트: reviewer 리뷰한 글 <b>좋다</b> 원문 <b>좋다</b>", row("review"))

        jdbcClient.sql("update pull_request set head_commit = 'c1'").update()
        jdbcClient.sql("update task_fix set result = 'HELD'").update()
        autoMerge("HELD", reason = "리뷰가 `넘겼다`")
        assertTrue(row("review").startsWith("사람에게 넘김 방금 병합해도 된다고 하지 않고 사람에게 넘겼습니다. 리뷰한 에이전트: reviewer 사람에게 넘긴 이유: 리뷰가 넘겼다"))
    }

    @Test
    @DisplayName("끝내지 못한 리뷰를 리뷰어가 병합하지 말라고 한 것처럼 적지 않는다")
    fun showsUnfinishedReview() {
        insert("PR_OPENED", fix = 1)
        pullRequest()
        attempt("att_1", 1)
        fix(1, "MERGE_REVIEW", result = "HELD", report = "${FixResult.REVIEW_UNFINISHED} 병합할 커밋이 검증을 통과하지 못했습니다.")
        autoMerge("HELD", reason = "병합 전 리뷰를 끝내지 못했습니다.")

        assertTrue(row("review").startsWith("사람에게 넘김 방금 리뷰를 끝내지 못해 사람에게 넘겼습니다. 리뷰할 에이전트: reviewer"), row("review"))

        // 한 번 더 할 것이면 아직 넘긴 것이 아니다.
        jdbcClient.sql("update auto_merge set status = 'WAITING', reason = '잠시 뒤 한 번 더 리뷰합니다.'").update()
        assertTrue(row("review").startsWith("끝나지 않음 방금 리뷰를 끝내지 못했습니다. 리뷰할 에이전트: reviewer 자동 병합: 잠시 뒤 한 번 더 리뷰합니다."), row("review"))
        jdbcClient.sql("delete from auto_merge").update()
        assertTrue(row("review").startsWith("끝나지 않음 방금 리뷰를 끝내지 못했습니다. 리뷰할 에이전트: reviewer 리뷰한 글"), row("review"))
    }

    @Test
    @DisplayName("검증해 push한 commit과 PR의 마지막 commit이 다르면 앞의 commit을 검증한 것이라고 한다. 사람이 더한 commit이 없어도 그렇다")
    fun showsStaleChecks() {
        insert("PR_OPENED")
        pullRequest()
        attempt("att_1", 1)
        verified("att_1", changed = 1)
        checks("att_1", "." to "make")
        jdbcClient.sql("update task_attempt set pushed_commit = 'c1'").update()
        assertTrue(row("checks").startsWith("통과 "), row("checks"))

        jdbcClient.sql("update pull_request set head_commit = 'c2'").update()
        assertTrue(row("checks").startsWith("지난 커밋 ") && "앞의 커밋(c1)을 검증했습니다. 그 뒤에 바뀐 것은 보지 않았습니다." in row("checks"), row("checks"))

        // push한 commit을 남기기 전의 것이라도, 사람이 더한 것이 있으면 지금의 PR을 본 것이 아니다.
        jdbcClient.sql("update task_attempt set pushed_commit = null").update()
        assertTrue(row("checks").startsWith("통과 "), row("checks"))
        jdbcClient.sql("update pull_request set person_commits = 3").update()
        assertTrue(row("checks").startsWith("지난 커밋 ") && "사람이 더한 커밋 3개는 보지 않았습니다." in row("checks"), row("checks"))

        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6), ci_status = 'RUNNING'").update()
        assertTrue(row("ci").startsWith("알 수 없음 ") && "그 뒤에 어떻게 끝났는지는 모릅니다." in row("ci"), row("ci"))
    }

    @Test
    @DisplayName("push한 뒤에 떨어진 시도도 PR에 들어 있으면 그 검증을 보인다. 방금 push했으면 앞의 commit이라고 하지 않는다")
    fun choosesRejectedButPushed() {
        insert("PR_OPENED", fix = 1)
        pullRequest()
        attempt("att_1", 1)
        verified("att_1", changed = 1, skip = "NO_MATCH")
        // PR을 여는 것이 거절돼 떨어졌고, 사람이 같은 branch로 PR을 열었다.
        jdbcClient.sql("update task_attempt set pushed_commit = 'c1', rejected = true").update()
        fix(1, "CI", result = "PUSHED")
        attempt("att_2", 2, fix = 1)
        verified("att_2", changed = 1)
        checks("att_2", "." to "make")
        jdbcClient.sql("update task_attempt set pushed_commit = 'c2' where id = 'att_2'").update()
        jdbcClient.sql("update pull_request set head_commit = 'c2'").update()
        assertTrue(row("checks").startsWith("일부만 통과 ") && "1번째 실행(실행 안 함)" in row("checks"), row("checks"))

        // PR을 다시 읽기 전에는 고치기 전의 commit이 적혀 있다.
        jdbcClient.sql("update pull_request set head_commit = 'f1'").update()
        assertTrue(row("checks").startsWith("PR 확인 중 ") && "검증한 커밋(c2)을 방금 PR에 올렸습니다." in row("checks") && "그 뒤에 바뀐 것은" !in row("checks"), row("checks"))
        // 오래 그대로거나 PR이 끝났으면 기다릴 것이 아니다.
        jdbcClient.sql("update task_fix set finished_at = finished_at - interval 11 minute").update()
        assertTrue(row("checks").startsWith("지난 커밋 "), row("checks"))
        jdbcClient.sql("update task_fix set finished_at = finished_at + interval 11 minute").update()
        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6)").update()
        assertTrue(row("checks").startsWith("지난 커밋 "), row("checks"))
        jdbcClient.sql("update pull_request set state = 'OPEN', ended_at = null").update()

        // 떨어진 시도의 것이 PR에 들어갔고, 통과한 다음 시도의 것은 들어가지 않았다.
        jdbcClient.sql("update pull_request set head_commit = 'c2'").update()
        jdbcClient.sql("update task_attempt set rejected = true, check_failure = '출력' where id = 'att_2'").update()
        checks("att_2", "." to "make", outcome = "FAILED")
        attempt("att_3", 3, fix = 1)
        verified("att_3", changed = 1)
        checks("att_3", "." to "make third")
        assertTrue(row("checks").startsWith("실패 ") && "그 뒤의 고치기는 PR에 더했다는 기록이 없습니다." in row("checks"), row("checks"))
    }

    @Test
    @DisplayName("누가 병합했는지와, 병합한 뒤의 CI를 보았는지 보인다")
    fun showsMerge() {
        insert("PR_OPENED")
        pullRequest()
        attempt("att_1", 1)
        assertEquals("아직 PR이 열려 있습니다.", row("merge"))

        jdbcClient.sql("update pull_request set state = 'MERGED', ended_at = utc_timestamp(6)").update()
        assertEquals("사람이 병합 방금 ADE가 아니라 사람이 GitHub에서 병합했습니다.", row("merge"))
        assertEquals("확인 안 함 병합한 뒤의 CI를 본 기록이 없습니다. 통과했다는 뜻이 아닙니다.", row("after"))
        assertTrue("PR이 끝나기 전에 마지막으로 읽은 것입니다." in row("ci"))

        baseCi("FAILED")
        assertEquals("실패 병합한 커밋에서 기준 브랜치의 CI가 실패했습니다.", row("after"))
        // 맨 위와 근거가 다른 말을 하지 않는다.
        assertTrue("병합한 뒤 CI가 실패했습니다" in page().text, page().text)
        jdbcClient.sql("update pull_request set after_recovered_at = utc_timestamp(6)").update()
        assertTrue(row("after").startsWith("복구됨 병합한 커밋에서"))
        assertTrue("PR이 병합되어 끝났습니다" in page().text, page().text)

        baseCi("FAILED")
        autoMerge("MERGED", after = "FAILED", revert = "https://github.com/octo/sample/pull/9")
        assertEquals("ADE가 병합 방금 프로젝트의 자동 병합 규칙에 따라 ADE가 병합했습니다. 사람의 승인은 기다리지 않았습니다.", row("merge"))
        assertEquals("실패 병합한 커밋에서 기준 브랜치의 CI가 실패했습니다. 되돌리는 PR #9", row("after"))
        listOf("PASSED" to "통과", "WATCHING" to "확인 중", "UNKNOWN" to "알 수 없음").forEach { (after: String, label: String) ->
            baseCi(after)
            assertTrue(row("after").startsWith("$label "), label)
        }

        jdbcClient.sql("delete from auto_merge").update()
        jdbcClient.sql("update pull_request set state = 'CLOSED', after_status = null, after_since = null").update()
        assertEquals("닫힘 방금 병합하지 않고 PR을 닫았습니다.", row("merge"))
        assertFalse("id=\"evidence-after\"" in page().html)
    }

    @Test
    @DisplayName("바뀐 것이 없으면 agent의 말과 검증까지만 보인다. 실행한 적이 없거나 Goal을 나누는 작업이면 아무것도 보이지 않는다")
    fun hidesWhatDoesNotApply() {
        insert("NO_CHANGES")
        assertFalse("근거" in page().text)

        attempt("att_1", 1)
        verified("att_1", changed = 0, skip = "NO_CHANGES")
        assertEquals("실행 안 함 방금 바뀐 파일이 없어 실행한 검증이 없습니다.", row("checks"))
        assertEquals(listOf("agent", "checks"), Regex("<li id=\"evidence-([a-z]+)\"").findAll(page().html).map { it.groupValues[1] }.toList())

        jdbcClient.sql("update task set kind = 'PLAN'").update()
        assertFalse("근거" in page().text)
        assertFalse("검증" in page().lines)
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
    private fun baseCi(status: String) {
        jdbcClient.sql("update pull_request set after_status = ?, after_since = utc_timestamp(6), after_recovered_at = null").param(status).update()
    }

    private fun autoMerge(status: String, reason: String? = null, after: String? = null, revert: String? = null) {
        val project: Project = projects.create(projects.viewer(), name = "octo/sample-$status".lowercase())
        jdbcClient.sql("insert into project_auto_merge (project_id, enabled, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, true, 'reviewer', 'MERGE', 10, 300, '', 1, utc_timestamp(6))").param(project.id.value).update()
        jdbcClient.sql("update task set project_id = ?").param(project.id.value).update()
        jdbcClient.sql(
            "insert into auto_merge (task_id, status, head_commit, head_since, reason, policy_version, updated_at, merge_commit, after_status, revert_url) values ('tsk_1', :status, 'c1', utc_timestamp(6), :reason, 1, utc_timestamp(6), if(:after is null, null, 'm1'), :after, :revert)",
        ).param("status", status).param("reason", reason).param("after", after).param("revert", revert).update()
    }
}
