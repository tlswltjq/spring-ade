package com.ade.application

import com.ade.FakeModelConversations
import com.ade.FakeRepositorySnapshots
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.WithoutSubscription
import com.ade.cutConnections
import com.ade.domain.AnalysisId
import com.ade.domain.AnalysisNotCancelableException
import com.ade.domain.AnalysisNotWaitingException
import com.ade.domain.AnalysisRecord
import com.ade.domain.AnalysisStatus
import com.ade.domain.AnswerState
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.ModelCallException
import com.ade.domain.ModelReply
import com.ade.domain.ModelUsage
import com.ade.domain.QuestionsUnansweredException
import com.ade.domain.ReplyEnding
import com.ade.domain.TaskClaimer
import com.ade.domain.ToolCall
import com.ade.testAgent
import com.ade.testAnalyst
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.mysql.MySQLContainer

// 접수한 분석을 가짜 모델로 끝까지 실행한다. 분석 하나는 1.2달러를 예약한다(상한 1달러). 자원 anthropic-key의 예산은 100달러다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
@ExtendWith(WithoutSubscription::class)
class RunNextAnalysisTest(
    @param:Autowired private val submitAnalysis: SubmitAnalysis,
    @param:Autowired private val getAnalysis: GetAnalysis,
    @param:Autowired private val runNextAnalysis: RunNextAnalysis,
    @param:Autowired private val cancelAnalysis: CancelAnalysis,
    @param:Autowired private val answerQuestion: AnswerQuestion,
    @param:Autowired private val continueAnalysis: ContinueAnalysis,
    @param:Autowired private val dismissAnalysis: DismissAnalysis,
    @param:Autowired private val submitTask: SubmitTask,
    @param:Autowired private val taskClaimer: TaskClaimer,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val model: FakeModelConversations,
    @param:Autowired private val snapshots: FakeRepositorySnapshots,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val mysql: MySQLContainer,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
) {
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("analysis_question", "analysis_proposal", "analysis", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
        model.reset()
        snapshots.reset()
        registerAgent.execute(testAnalyst())
        registerAgent.execute(testAgent())
    }

    @Test
    @DisplayName("분석을 실행해 제안과 쓴 것을 남기고, 쓴 만큼만 예산에서 뺀다")
    fun savesPlan() {
        val id: AnalysisId = submit(1)
        model.onSend = { assertEquals("1|1.200000|0.000000", usage()) }
        model.replies += reply("read_file", """{"path":"README.md"}""")
        model.replies += reply("submit_plan", PLAN)

        assertEquals(0, runNextAnalysis.execute())

        with(getAnalysis.execute(id).record) {
            assertEquals("SUCCEEDED|나눈다|null|2|1", "${analysis.status}|$summary|$failureReason|$modelCalls|$toolCalls")
            assertEquals("claude-opus-5-6|anthropic-key|${FakeRepositorySnapshots.COMMIT}", "$model|$resourceName|$commit")
            assertEquals(listOf("a|A를 고친다|작다|[README.md]|null", "b|B를 고친다|따로다|[README.md]|1"), proposals.map { it.proposal }.map { "${it.scope}|${it.instruction}|${it.reason}|${it.evidenceFiles}|${it.after}" })
            assertEquals("1 무엇으로 할까 [가, 나] 2 쉽다 null", questions.single().run { "$number ${question.text} ${question.options} ${question.recommended} ${question.reason} $answer" })
            // 한 번에 입력 1만, 출력 1천 token이다.
            assertEquals("20000 2000 0.120000 true", usage!!.run { "${models.single().inputTokens} ${models.single().outputTokens} ${models.single().estimatedCostUsd} $complete" })
            assertEquals(BigDecimal("0.120000"), chargedUsd)
            assertNotNull(finishedAt)
        }
        assertEquals("0|0.000000|0.120000", usage())
        assertEquals(0, count("task"))
    }

    @Test
    @DisplayName("질문만 낸 분석에 답하고 이어 가면 새 분석이 같은 이슈의 답만 받는다. 되풀이하면 마지막 다섯 번의 것을 먼저 답한 것부터 받는다")
    fun continuesFromAnswers() {
        // 다른 이슈의 답과, 제안이 있는 분석의 답은 넘기지 않는다. 뒤의 것은 제안을 맡길 때 지시에 붙는다.
        listOf(2 to question("다른 이슈"), 1 to PLAN).forEach { (issue, plan) ->
            val other: AnalysisId = submit(issue)
            model.replies += reply("submit_plan", plan)
            runNextAnalysis.execute()
            answerQuestion.execute(other, 1, 1, null)
            assertEquals(if (issue == 2) AnswerState.WAITING else null, getAnalysis.execute(other).answer?.state)
        }
        assertThrows(AnalysisNotWaitingException::class.java) { continueAnalysis.execute(AnalysisId(jdbcClient.sql("select id from analysis where issue_number = 1").query(String::class.java).single())) }

        var id: AnalysisId = submit(1)
        (1..6).forEach { round ->
            model.replies += reply("submit_plan", question("질문 $round"))
            runNextAnalysis.execute()
            assertEquals((maxOf(1, round - 5)..<round).map { "- 질문 $it" }, model.setup.message.lines().filter { it.startsWith("- ") })
            assertThrows(QuestionsUnansweredException::class.java) { continueAnalysis.execute(id) }
            // 마지막에는 선택지를 고르고 조건을 덧붙인다.
            answerQuestion.execute(id, 1, 1.takeIf { round == 6 }, "답 $round")
            val next: AnalysisId = continueAnalysis.execute(id).id
            assertEquals(AnswerState.FOLLOWED_UP to next, getAnalysis.execute(id).answer?.run { state to newerAnalysis })
            id = next
        }
        model.replies += reply("submit_plan", PLAN)
        runNextAnalysis.execute()
        assertEquals((2..5).map { "답 $it" } + "가", model.setup.message.lines().filter { it.startsWith("  답(") }.map { it.substringAfter(": ") })
        assertTrue("- 질문 6\n" in model.setup.message && model.setup.message.endsWith(": 가\n  덧붙인 말: 답 6"), model.setup.message)
        assertEquals("null", "${getAnalysis.execute(id).answer}")
    }

    @Test
    @DisplayName("이어 가기를 동시에 여러 번 눌러도 분석은 하나다. 그만두기와 겹쳐도 이어 간 뒤에는 그만둘 수 없다")
    fun continuesOnce() {
        val id: AnalysisId = submit(1)
        model.replies += reply("submit_plan", question("무엇으로 할까"))
        runNextAnalysis.execute()
        answerQuestion.execute(id, 1, 1, null)

        val executor = Executors.newVirtualThreadPerTaskExecutor()
        val ids: List<AnalysisId> = executor.use { (1..8).map { _ -> it.submit(Callable { continueAnalysis.execute(id).id }) }.map { future -> future.get(30, TimeUnit.SECONDS) } }

        assertEquals(1, ids.distinct().size)
        assertEquals(2, count("analysis"))
        assertThrows(AnalysisNotWaitingException::class.java) { dismissAnalysis.execute(id) }
        assertEquals(0, count("analysis where dismissed_at is not null"))
    }

    @Test
    @DisplayName("바꿀 것이 없다는 결과도 성공이다. 실패하면 이유를 남기고, 쓴 양을 모르면 예약한 금액을 모두 뺀다")
    fun savesOtherEndings() {
        val empty: AnalysisId = submit(1)
        model.replies += reply("submit_plan", """{"summary":"이미 되어 있다","questions":[],"proposals":[]}""")
        runNextAnalysis.execute()
        with(getAnalysis.execute(empty).record) { assertEquals("SUCCEEDED 이미 되어 있다 0", "${analysis.status} $summary ${proposals.size}") }

        // 요청은 갔는데 답을 받지 못했다.
        val lost: AnalysisId = submit(2)
        model.endless = { throw ModelCallException("답을 받지 못했습니다.", mayHaveUsedTokens = true, RuntimeException()) }
        runNextAnalysis.execute()
        with(getAnalysis.execute(lost).record) {
            assertEquals("FAILED 답을 받지 못했습니다. false 0 1.200000", "${analysis.status} $failureReason ${usage?.complete} ${usage?.models?.size} $chargedUsd")
        }

        // 모델을 부르기 전에 실패했다.
        val early: AnalysisId = submit(3)
        snapshots.onTake = { error("clone 실패") }
        runNextAnalysis.execute()
        with(getAnalysis.execute(early).record) { assertEquals("FAILED null 0.000000", "${analysis.status} $usage $chargedUsd") }
    }

    @Test
    @DisplayName("GitHub에 닿지 않으면 기다렸다가 이어 하고, 모델의 답을 받은 순간 DB가 끊겼으면 다시 닿을 때 저장한다. 끝난 때는 답을 받은 때다")
    fun waitsForOutages() {
        val id: AnalysisId = submit(1)
        var takes = 0
        snapshots.onTake = { if (takes++ == 0) throw GitHubUnavailableException("502") }
        lateinit var answeredAt: Instant
        model.onSend = {
            mysql.cutConnections()
            answeredAt = Instant.now()
        }
        model.replies += reply("submit_plan", """{"summary":"이미 되어 있다","questions":[],"proposals":[]}""")

        runNextAnalysis.execute()

        assertEquals(2, takes)
        with(getAnalysis.execute(id).record) {
            assertEquals("SUCCEEDED 이미 되어 있다", "${analysis.status} $summary")
            // 다시 저장하기까지 1초를 기다린다(OutageWaiter).
            assertTrue(finishedAt!! < answeredAt.plusMillis(900)) { "$answeredAt $finishedAt" }
        }
    }

    @Test
    @DisplayName("실행 중에 서버가 멈춘 분석은 다음에 INTERRUPTED로 끝내고, 다시 실행하지 않는다. 예약한 금액을 모두 뺀다")
    fun finishesInterrupted() {
        val id: AnalysisId = submit(1)
        model.endless = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) { runNextAnalysis.execute() }
        assertEquals(AnalysisStatus.RUNNING, getAnalysis.execute(id).record.analysis.status)

        assertEquals(1, runNextAnalysis.execute())

        with(getAnalysis.execute(id).record) {
            assertEquals(AnalysisStatus.INTERRUPTED, analysis.status)
            assertTrue("서버가 멈췄거나" in failureReason!!)
            assertEquals(BigDecimal("1.200000"), chargedUsd)
        }
        assertEquals(1, model.received.size)
        assertEquals(0, runNextAnalysis.execute())
    }

    @Test
    @DisplayName("실행 중에 취소하면 모델을 더 부르지 않고 CANCELED로 끝낸다. 그때까지 쓴 만큼만 뺀다")
    fun stopsWhenCanceled() {
        val id: AnalysisId = submit(1)
        model.onSend = { cancelAnalysis.execute(id) }
        model.replies += reply("read_file", """{"path":"README.md"}""")
        model.replies += reply("submit_plan", PLAN)

        runNextAnalysis.execute()

        assertEquals("CANCELED null null 1 1 0.060000 0", canceled(id))
        assertEquals(1, model.received.size)
        assertEquals("0|0.000000|0.060000", usage())
    }

    @Test
    @DisplayName("취소를 받은 뒤에 나온 제안은 저장하지 않는다. 그사이 서버가 멈췄어도 CANCELED로 끝낸다")
    fun keepsCancelPromise() {
        val planned: AnalysisId = submit(1)
        model.onSend = { cancelAnalysis.execute(planned) }
        model.replies += reply("submit_plan", PLAN)
        runNextAnalysis.execute()
        assertEquals("CANCELED null null 1 0 0.060000 0", canceled(planned))

        val stopped: AnalysisId = submit(2)
        model.onSend = { cancelAnalysis.execute(stopped) }
        model.endless = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) { runNextAnalysis.execute() }
        assertEquals(1, runNextAnalysis.execute())
        assertEquals("CANCELED null null null null 1.200000 0", canceled(stopped))
    }

    private fun canceled(id: AnalysisId): String =
        with(getAnalysis.execute(id).record) { "${analysis.status} $summary $failureReason $modelCalls $toolCalls $chargedUsd ${proposals.size}" }

    @Test
    @DisplayName("결과를 저장하지 못하면 제안도 남지 않고, 다음에 INTERRUPTED로 끝낸다")
    fun savesResultAtOnce() {
        val id: AnalysisId = submit(1)
        // 두 번째 제안의 자리에 이미 다른 행이 있어, 상태와 첫 제안을 저장한 뒤에 실패한다.
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, scope, instruction, reason, evidence_files) values (?, 2, null, '앞의 것', '이유', '[]')").param(id.value).update()
        model.replies += reply("submit_plan", PLAN)

        assertThrows(RuntimeException::class.java) { runNextAnalysis.execute() }

        assertEquals(1, count("analysis_proposal"))
        assertEquals(1, runNextAnalysis.execute())
        assertEquals(AnalysisStatus.INTERRUPTED, getAnalysis.execute(id).record.analysis.status)
    }

    @Test
    @DisplayName("작업과 분석이 같은 자원의 예산을 함께 쓴다. 모자라면 기다리고, 돌아오면 실행한다")
    fun sharesBudgetWithTasks() {
        // 6달러가 남는다. 작업 하나(6달러)를 시작하면 분석을 시작할 수 없다.
        insertCharged("94")
        submitTask.execute("octo/sample", 9, null, null, null, emptyList())
        val id: AnalysisId = submit(1)
        assertNotNull(taskClaimer.claim())

        runNextAnalysis.execute()
        assertEquals(AnalysisStatus.QUEUED, getAnalysis.execute(id).record.analysis.status)
        assertEquals(0, model.received.size)

        jdbcClient.sql("update task_attempt set status = 'FAILED', charged_usd = 0 where status = 'RUNNING'").update()
        jdbcClient.sql("update task set status = 'FAILED'").update()
        submitTask.execute("octo/sample", 10, null, null, null, emptyList())
        model.onSend = { assertNull(taskClaimer.claim(), "분석이 예약한 만큼 모자라 작업이 기다린다") }
        model.replies += reply("submit_plan", PLAN)
        runNextAnalysis.execute()
        assertEquals(AnalysisStatus.SUCCEEDED, getAnalysis.execute(id).record.analysis.status)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    @DisplayName("같은 자원을 쓰는 작업과 분석이 동시에 예약해도 예산을 넘기지 않는다")
    fun reservesConcurrently(taskFirst: Boolean) {
        // 6.1달러가 남아 작업(6달러)과 분석(1.2달러) 가운데 하나만 들어간다.
        insertCharged("93.9")
        submitTask.execute("octo/sample", 100, null, null, null, emptyList())
        val id: AnalysisId = submit(1)
        val taskClaimed = CountDownLatch(1)
        // 작업의 예약이 끝날 때까지 분석을 붙잡아 둔다. 먼저 끝나면 둘이 겹친 것을 볼 수 없다.
        model.onSend = { assertTrue(taskClaimed.await(10, TimeUnit.SECONDS)) }
        model.replies += reply("submit_plan", PLAN)
        val claimTask: () -> Boolean = { (taskClaimer.claim() != null).also { taskClaimed.countDown() } }
        val analyze: () -> Boolean = { runNextAnalysis.execute(); true }

        Executors.newFixedThreadPool(2).use { pool ->
            val running: MutableList<Future<Boolean>> = mutableListOf()
            // 자원의 행을 잠가 두고, 둘이 정해 둔 순서로 그 앞에서 기다릴 때 푼다. 뒤의 것이 앞의 예약을 보는지 확인한다.
            transactionTemplate.executeWithoutResult {
                jdbcClient.sql("select name from resource where name = 'anthropic-key' for update").query(String::class.java).single()
                (if (taskFirst) listOf(claimTask, analyze) else listOf(analyze, claimTask)).forEach { start ->
                    running += pool.submit<Boolean>(start)
                    waitForLockWaits(running.size, "select name from resource%for update")
                }
            }
            running.forEach { it.get() }
        }

        assertEquals(if (taskFirst) AnalysisStatus.QUEUED else AnalysisStatus.SUCCEEDED, getAnalysis.execute(id).record.analysis.status)
        assertEquals(if (taskFirst) 1 else 0, count("task_attempt where status = 'RUNNING'"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    @DisplayName("취소와 끝내기가 겹치면 먼저 잠근 쪽을 따른다. 받은 취소는 CANCELED로 끝나고, 끝난 뒤의 취소는 거절한다")
    fun cancelsAtTheEnd(cancelFirst: Boolean) {
        val id: AnalysisId = submit(1)
        val asked = CountDownLatch(1)
        val answered = CountDownLatch(1)
        model.onSend = { asked.countDown(); assertTrue(answered.await(10, TimeUnit.SECONDS)) }
        model.replies += reply("submit_plan", PLAN)
        val waits: Array<String> = arrayOf("update analysis set status = 'CANCELED'%", "select cancel_requested from analysis%for update")

        Executors.newFixedThreadPool(2).use { pool ->
            val running: Future<Int> = pool.submit<Int> { runNextAnalysis.execute() }
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            lateinit var cancel: Future<Boolean>
            // 분석의 행을 잠가 두고, 둘이 정해 둔 순서로 그 앞에서 기다릴 때 푼다.
            transactionTemplate.executeWithoutResult {
                jdbcClient.sql("select id from analysis where id = ? for update").param(id.value).query(String::class.java).single()
                val startCancel: () -> Unit = {
                    cancel = pool.submit<Boolean> { try { cancelAnalysis.execute(id); true } catch (_: AnalysisNotCancelableException) { false } }
                }
                (if (cancelFirst) listOf(startCancel, answered::countDown) else listOf(answered::countDown, startCancel)).forEachIndexed { index, start ->
                    start()
                    waitForLockWaits(index + 1, *waits)
                }
            }
            running.get()
            assertEquals(cancelFirst, cancel.get())
        }

        assertEquals(if (cancelFirst) "CANCELED 0" else "SUCCEEDED 2", with(getAnalysis.execute(id).record) { "${analysis.status} ${proposals.size}" })
    }

    // 이 모양의 문장으로 잠금을 기다리는 연결이 그만큼 될 때까지 기다린다.
    private fun waitForLockWaits(expected: Int, vararg statements: String) {
        val deadline: Instant = Instant.now().plusSeconds(10)
        fun waiting(): Int = statements.sumOf {
            jdbcClient.sql("select count(*) from information_schema.processlist where id <> connection_id() and info like ?").param(it).query(Int::class.java).single()
        }
        while (waiting() < expected) {
            assertTrue(Instant.now().isBefore(deadline), "잠금을 기다리지 않는다")
            Thread.sleep(20)
        }
    }

    @Test
    @DisplayName("저장소가 설정에서 빠졌거나 자원의 설정이 맞지 않으면 실행하지 않고 이유를 남긴다. 뒤의 분석은 실행한다")
    fun rejectsUnrunnable() {
        val gone: AnalysisId = submit(1)
        val broken: AnalysisId = submit(2)
        val fine: AnalysisId = submit(3)
        jdbcClient.sql("update analysis set repo = 'octo/gone' where id = ?").param(gone.value).update()
        registerAgent.execute(testAnalyst(name = "broken"))
        jdbcClient.sql("update agent_version set budget_usd = 90 where agent_name = 'broken'").update()
        jdbcClient.sql("update analysis set agent_name = 'broken' where id = ?").param(broken.value).update()
        model.replies += reply("submit_plan", PLAN)

        runNextAnalysis.execute()

        assertTrue("ade.repositories" in failure(getAnalysis.execute(gone).record))
        assertTrue("ade.resources" in failure(getAnalysis.execute(broken).record))
        assertEquals(AnalysisStatus.SUCCEEDED, getAnalysis.execute(fine).record.analysis.status)
    }

    private fun failure(record: AnalysisRecord): String {
        assertEquals(AnalysisStatus.FAILED, record.analysis.status)
        return record.failureReason!!
    }

    private fun submit(issue: Int): AnalysisId = submitAnalysis.execute("octo/sample", issue, "analyst").analysis.id

    private fun question(text: String): String = """{"summary":"방향부터 정한다","questions":[{"question":"$text","options":["가","나"],"recommended":1,"reason":"쉽다"}],"proposals":[]}"""

    private fun reply(tool: String, arguments: String) =
        ModelReply(ReplyEnding.TOOL_CALLS, listOf(ToolCall("call", tool, arguments)), ModelUsage("claude-opus-5-6", 10_000, 1000, 0, 0, null))

    // "실행 중|예약한 금액|쓴 금액"
    private fun usage(): String = jdbcClient.sql(
        """
        select concat_ws('|', coalesce(sum(status = 'RUNNING'), 0), coalesce(sum(if(status = 'RUNNING', reserved_usd, 0)), 0), coalesce(sum(charged_usd), 0))
          from (select status, reserved_usd, charged_usd from analysis union all select status, reserved_usd, charged_usd from task_attempt) used
        """,
    ).query(String::class.java).single()

    private fun insertCharged(usd: String) {
        jdbcClient.sql(
            "insert into analysis (id, repo, issue_number, agent_name, status, created_at, resource_name, charged_usd) " +
                "values ('ana_old', 'octo/sample', 999, 'analyst', 'SUCCEEDED', utc_timestamp(6), 'anthropic-key', $usd)",
        ).update()
    }

    private fun count(from: String): Int = jdbcClient.sql("select count(*) from $from").query(Int::class.java).single()

    companion object {
        private const val PLAN = """{"summary":"나눈다","questions":[{"question":"무엇으로 할까","options":["가","나"],"recommended":2,"reason":"쉽다"}],"proposals":[
            {"scope":"a","instruction":"A를 고친다","reason":"작다","evidence_files":["README.md"]},
            {"scope":"b","instruction":"B를 고친다","reason":"따로다","evidence_files":["README.md"],"after":1}]}"""
    }
}
