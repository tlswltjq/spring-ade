package com.ade.application

import com.ade.FakeModelConversations
import com.ade.FakePullRequestComments
import com.ade.FakeRepositorySnapshots
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.AnalysisId
import com.ade.domain.IssueAuthor
import com.ade.domain.ModelReply
import com.ade.domain.ModelUsage
import com.ade.domain.PostedComment
import com.ade.domain.Remark
import com.ade.domain.ReplyEnding
import com.ade.domain.ToolCall
import com.ade.testAgent
import com.ade.testAnalyst
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

// 이슈의 댓글로 분석을 시작하고 결과를 답하는 흐름. 모델과 GitHub는 가짜다. 기본 분석 에이전트는 analyst다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class AnalyzeOnCommentTest(
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val submitAnalysis: SubmitAnalysis,
    @param:Autowired private val cancelAnalysis: CancelAnalysis,
    @param:Autowired private val answerQuestion: AnswerQuestion,
    @param:Autowired private val runNextAnalysis: RunNextAnalysis,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val model: FakeModelConversations,
    @param:Autowired private val snapshots: FakeRepositorySnapshots,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
) {
    // 서버가 저장소를 처음 본 때.
    private val startedAt: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600)

    @BeforeEach
    fun watch() {
        clean()
        model.reset()
        snapshots.reset()
        comments.reset()
        registerAgent.execute(testAgent())
        registerAgent.execute(testAnalyst())
        submitIssueRequests.execute()
        jdbcClient.sql("update issue_watch set started_at = :at, read_until = :at").param("at", startedAt.toString().removeSuffix("Z")).update()
    }

    @AfterEach
    fun clean() = listOf(
        "issue_request", "issue_watch", "reply", "analysis_question", "analysis_proposal", "analysis", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "pull_request",
        "task_fix", "task_prior", "task",
    ).forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("/ade 분석이라고 쓰면 분석을 하나 만들고, 끝나면 요약과 질문과 제안을 답한다. 작업은 만들지 않는다")
    fun analyzesOnce() {
        post(12, "/ade 분석\r\n로그인은 뺀다")

        repeat(3) { submitIssueRequests.execute() }
        assertEquals(listOf("12|analyst|QUEUED"), analyses())
        model.replies += plan(
            """{"summary":"@octo 나눈다. Fixes #12","questions":[{"question":"무엇으로 할까","options":["가","나"],"recommended":2,"reason":"쉽다"}],"proposals":[
            {"scope":"a","instruction":"A를 고친다","reason":"작다","evidence_files":["README.md"]},
            {"scope":"b","instruction":"B를 고친다","reason":"따로다","evidence_files":["README.md"],"after":1}]}""",
        )
        runNextAnalysis.execute()
        repeat(2) { sendReplies.execute() }

        assertEquals(2, comments.written.size, comments.written.toString())
        val id: String = rows("select id from analysis").single()
        assertTrue("이슈 분석을 접수했습니다. 완료되면 이 이슈에 결과를 남기겠습니다. (분석 `$id`)" in comments.written[0], comments.written[0])
        assertEquals(
            """
            분석을 완료했습니다. 작업 제안 2개와 먼저 결정해야 할 사항 1개가 있습니다. 아직 시작한 작업은 없습니다. ADE 화면 `/ui/analyses/$id`에서 답변한 뒤 진행할 작업을 선택해 주세요.

            @${'\u200B'}octo 나눈다. #12

            ### 결정이 필요한 사항 1

            무엇으로 할까

            1. 가
            2. 나 (추천)

            추천 이유: 쉽다

            ### 작업 제안 1: `a`

            A를 고친다

            이 단위로 나눈 이유: 작다

            ### 작업 제안 2: `b`

            B를 고친다

            이 단위로 나눈 이유: 따로다

            선행 작업: 제안 1번을 먼저 병합해야 합니다.
            """.trimIndent(),
            comments.written[1].substringAfter("-->\n"),
        )
        assertEquals(emptyList<String>(), rows("select id from task"))
    }

    @Test
    @DisplayName("같은 줄에 말이 이어지면 분석이 아니라 작업이다. PR의 댓글과 권한이 없는 사람의 댓글로는 분석하지 않는다")
    fun ignoresOthers() {
        post(1, "/ade 분석 화면의 글자를 고친다")
        post(2, "/ade 분석", isPullRequest = true)
        post(3, "/ade 분석", association = "NONE")

        submitIssueRequests.execute()

        assertEquals(emptyList<String>(), analyses())
        assertEquals(listOf("분석 화면의 글자를 고친다"), rows("select instruction from task"))
    }

    @Test
    @DisplayName("설정 파일에 적은 저장소에서는 목표를 시작하지 못한다고 답한다. 작업으로 맡지 않는다")
    fun refusesGoal() {
        post(1, "/ade 목표")

        submitIssueRequests.execute()

        assertEquals(emptyList<String>(), rows("select id from task"))
        assertEquals(1, rows("select body from reply").count { "이 서버에서는 목표 기능을 사용할 수 없습니다" in it })
    }

    @Test
    @DisplayName("제안이 없으면 다음에 할 일을 답한다")
    fun reportsWithoutProposals() {
        post(1, "/ade 분석")
        post(2, "/ade 분석")
        submitIssueRequests.execute()
        model.replies += plan("""{"summary":"이미 되어 있다","questions":[],"proposals":[]}""")
        model.replies += plan("""{"summary":"방향부터 정한다","questions":[{"question":"무엇으로 할까","options":["가","나"],"recommended":1,"reason":"쉽다"}],"proposals":[]}""")
        repeat(2) { runNextAnalysis.execute() }

        assertAnswers("이슈 분석을 접수했습니다", "이슈 분석을 접수했습니다", "진행할 작업이 없다고 판단했습니다", "이슈에 답변을 작성한 뒤 `/ade 분석`이라고 새로 작성하거나, ADE 화면 `/ui/analyses/${id(2).value}`에서 답변하고 분석을 이어서 진행해 주세요.")

        // 화면에서 답만 적어 두고 댓글로 다시 분석해도 그 답을 넘긴다.
        answerQuestion.execute(id(2), 1, 2, null)
        post(2, "/ade 분석")
        submitIssueRequests.execute()
        model.replies += plan("""{"summary":"이미 되어 있다","questions":[],"proposals":[]}""")
        runNextAnalysis.execute()
        assertTrue(Regex("- 무엇으로 할까\\n {2}답\\([^)]+\\): 나$").containsMatchIn(model.setup.message), model.setup.message)
    }

    @Test
    @DisplayName("실패, 취소, 서버 중단, 실행할 수 없음을 모두 답한다. API로 시작한 분석에는 답하지 않는다")
    fun reportsEnds() {
        (1..5).forEach { post(it, "/ade 분석") }
        submitIssueRequests.execute()
        submitAnalysis.execute("octo/sample", 6, "analyst")
        jdbcClient.sql("update analysis set created_at = created_at + interval issue_number second").update()
        sendReplies.execute()
        comments.written.clear()

        cancelAnalysis.execute(id(1))
        snapshots.onTake = { error("clone 실패") }
        runNextAnalysis.execute()
        snapshots.reset()
        model.onSend = { cancelAnalysis.execute(id(3)) }
        model.replies += plan("""{"summary":"늦었다","questions":[],"proposals":[]}""")
        runNextAnalysis.execute()
        model.reset()
        model.endless = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) { runNextAnalysis.execute() }
        // 다음에 꺼내기 전에 앞의 것을 끝낸다. 5번은 접수한 뒤에 저장소가 설정에서 빠졌다.
        jdbcClient.sql("update analysis set repo = 'octo/gone' where issue_number = 5").update()
        model.reset()
        model.replies += plan("""{"summary":"API로 했다","questions":[],"proposals":[]}""")
        runNextAnalysis.execute()

        assertEquals(listOf("1|analyst|CANCELED", "2|analyst|FAILED", "3|analyst|CANCELED", "4|analyst|INTERRUPTED", "5|analyst|FAILED", "6|analyst|SUCCEEDED"), analyses())
        assertAnswers("분석을 취소했습니다", "분석을 완료하지 못했습니다", "분석을 취소했습니다", "서버가 멈췄거나", "ade.repositories")
    }

    @Test
    @DisplayName("이 이슈의 분석이 진행 중이면 그 결과를 한 번만 답한다. 끝난 뒤에 쓰면 새로 분석한다")
    fun joinsActive() {
        submitAnalysis.execute("octo/sample", 1, "analyst")
        post(1, "/ade 분석")
        post(1, "/ade 분석")
        submitIssueRequests.execute()
        model.replies += plan("""{"summary":"그대로 둔다","questions":[],"proposals":[]}""")
        runNextAnalysis.execute()
        post(1, "/ade 분석")
        submitIssueRequests.execute()

        assertEquals(listOf("1|analyst|SUCCEEDED", "1|analyst|QUEUED"), analyses())
        assertAnswers("이미 분석 중입니다", "이미 분석 중입니다", "그대로 둔다", "이슈 분석을 접수했습니다")
    }

    @Test
    @DisplayName("진행 중인 분석에 이으려는 순간에 그 분석이 끝나면 새로 분석한다")
    fun analyzesAgainWhenActiveEnds() {
        val first: AnalysisId = submitAnalysis.execute("octo/sample", 1, "analyst").analysis.id
        post(1, "/ade 분석")
        lateinit var submitting: Thread
        // 그 분석의 행을 잠가, 읽은 뒤 이으려고 기다리게 한다. 그사이에 끝낸다.
        transactionTemplate.executeWithoutResult {
            jdbcClient.sql("select id from analysis where id = ? for update").param(first.value).query(String::class.java).single()
            submitting = Thread.ofVirtual().start { submitIssueRequests.execute() }
            val deadline: Instant = Instant.now().plusSeconds(10)
            while (rows("select id from information_schema.processlist where id <> connection_id() and info like 'select id from analysis%active = 1 for update'").isEmpty()) {
                assertTrue(Instant.now().isBefore(deadline), "앞의 분석을 기다리지 않는다")
                Thread.sleep(20)
            }
            jdbcClient.sql("update analysis set status = 'CANCELED' where id = ?").param(first.value).update()
        }
        submitting.join()

        assertEquals(listOf("1|analyst|CANCELED", "1|analyst|QUEUED"), analyses())
        assertAnswers("이슈 분석을 접수했습니다")
    }

    @Test
    @DisplayName("다른 에이전트가 분석하는 중이거나 분석을 맡을 에이전트가 없으면 맡지 않고 이유를 답한다")
    fun refuses() {
        registerAgent.execute(testAnalyst(name = "second-analyst"))
        submitAnalysis.execute("octo/sample", 1, "second-analyst")
        post(1, "/ade 분석")
        submitIssueRequests.execute()
        listOf("delete from agent_version where agent_name = 'analyst'", "delete from agent where name = 'analyst'").forEach { jdbcClient.sql(it).update() }
        post(2, "/ade 분석")
        repeat(2) { submitIssueRequests.execute() }

        assertEquals(listOf("1|second-analyst|QUEUED"), analyses())
        assertAnswers("다른 에이전트가 이 이슈를 분석하고 있습니다", "`ade.default-analyst`")
    }

    @Test
    @DisplayName("답을 적지 못하면 분석도 남지 않고, 다음에 다시 접수한다")
    fun submitsAtOnce() {
        post(1, "/ade 분석")
        jdbcClient.sql("alter table reply add constraint ck_test check (issue_number <> 1)").update()
        try {
            submitIssueRequests.execute()
        } finally {
            jdbcClient.sql("alter table reply drop check ck_test").update()
        }
        assertEquals("0|0", rows("select concat((select count(*) from analysis), '|', (select count(*) from issue_request))").single())

        submitIssueRequests.execute()
        assertEquals(listOf("1|analyst|QUEUED"), analyses())
    }

    @Test
    @DisplayName("첫 줄이 /ade 분석뿐일 때만 분석을 시킨 것이다")
    fun recognizesRequest() {
        fun requests(body: String): Boolean = Remark("url", IssueAuthor("octo", "OWNER"), body, startedAt).requestsAnalysis
        listOf("/ade 분석", " /ade  분석 ", "/ade 분석\n로그인은 뺀다", "\n/ade 분석\r\n로그인은 뺀다").forEach { assertTrue(requests(it), it) }
        listOf("/ade", "분석", "/ade 분석해 줘", "/ade 분석 화면", "/ade 고친다\n분석", "/ade\n분석", "/ade분석").forEach { assertFalse(requests(it), it) }
    }

    // 서버가 단 답을 차례대로 본다.
    private fun assertAnswers(vararg expected: String) {
        sendReplies.execute()
        assertEquals(expected.size, comments.written.size, comments.written.toString())
        expected.forEachIndexed { index, text -> assertTrue(text in comments.written[index], comments.written[index]) }
    }

    private fun post(issue: Int, body: String, association: String = "OWNER", isPullRequest: Boolean = false) {
        val number: Int = comments.posted.size
        val writtenAt: Instant = startedAt.plusSeconds(number + 1L)
        comments.posted += PostedComment(issue, isPullRequest, Remark("url-$number", IssueAuthor("octo", association), body, writtenAt), writtenAt)
    }

    private fun plan(arguments: String) =
        ModelReply(ReplyEnding.TOOL_CALLS, listOf(ToolCall("call", "submit_plan", arguments)), ModelUsage("claude-opus-5-6", 10_000, 1000, 0, 0, null))

    private fun id(issue: Int) = AnalysisId(rows("select id from analysis where issue_number = $issue").single())

    private fun analyses(): List<String> = rows("select concat_ws('|', issue_number, agent_name, status) from analysis order by issue_number, created_at")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()
}
