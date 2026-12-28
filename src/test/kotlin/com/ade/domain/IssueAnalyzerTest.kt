package com.ade.domain

import com.ade.FakeGitHubPictures
import com.ade.FakeIssueReader
import com.ade.FakeModelConversations
import com.ade.FakeRepositorySnapshots
import com.ade.TestClock
import com.ade.testRuntime
import com.ade.testAgent
import com.ade.testAssignment
import com.ade.testResource
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper

// 가짜 모델로 반복과 상한을 확인한다. 가격은 입력 token 하나에 1달러다.
class IssueAnalyzerTest {
    private val json: JsonMapper = JsonMapper.builder().build()
    private val issueReader = FakeIssueReader()
    private val snapshots = FakeRepositorySnapshots()
    private val model = FakeModelConversations()
    private val clock = TestClock()
    private val pictures = FakeGitHubPictures()
    private var price = ModelPrice(BigDecimal(1_000_000), BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE)
    private var agent: AgentProfile = testAgent(allowedTools = listOf("list_files", "read_file"), budgetUsd = BigDecimal(1000))

    @BeforeEach
    fun createFiles() {
        snapshots.files["src/A.kt"] = "class A"
    }

    private fun analyze(modelCalls: Int = 40, toolCalls: Int = 150, earlier: List<QuestionRecord> = emptyList(), canceled: () -> Boolean = { false }): AnalysisResult {
        val analyzer = IssueAnalyzer(
            issueReader, snapshots, model, PictureCollector(pictures, clock), AnalysisTools(snapshots, issueReader, json), PlanReader(snapshots, json),
            ModelPrices(mapOf("some-model" to price)), AnalysisLimits(modelCalls, toolCalls),
            OutageWaiter(RecoveryPolicy(maxInterruptions = 1, outageLimit = Duration.ofMinutes(1)), TransactionTemplate()), clock, { clock.now += it },
        )
        val repository = TargetRepository("octo/sample", "develop", testRuntime(), emptyList())
        return analyzer.analyze(AnalysisJob(repository, 12, testAssignment(agent, testResource(ResourceType.ANTHROPIC_API_KEY)), earlier, canceled))
    }

    @Test
    @DisplayName("도구의 결과를 돌려주다가 제안을 받으면 끝낸다. 읽은 commit과 쓴 것을 모두 남긴다")
    fun returnsPlan() {
        model.replies += reply(call("read_file", """{"path":"src/A.kt"}"""), call("read_file", """{"path":"../secret"}"""))
        model.replies += reply(call("submit_plan", PLAN))

        val result: AnalysisResult = analyze()

        assertNull(result.failureReason)
        with(checkNotNull(result.plan)) {
            assertEquals("나눈다", summary)
            assertEquals("a|A를 고친다|작다|[src/A.kt]", proposals.single().run { "$scope|$instruction|$reason|$evidenceFiles" })
        }
        assertEquals(listOf(true, false), model.received[1].map { "class A" in it.text })
        assertTrue(model.received[1][1].text.startsWith("오류: "))
        assertEquals("2 2 ${FakeRepositorySnapshots.COMMIT}", "${result.modelCalls} ${result.toolCalls} ${result.commit}")
        assertEquals("2 2.000000 true", result.usage.run { "${this!!.models.single().inputTokens} ${models.single().estimatedCostUsd} $complete" })
        assertEquals(listOf("list_files", "read_file", "submit_plan"), model.setup.tools.map { it.name })
        assertTrue("octo/sample" in model.setup.instructions && "제목" in model.setup.message)
        assertTrue(model.closed)
    }

    @Test
    @DisplayName("이슈에 붙은 그림을 첫 메시지와 함께 보낸다. 금액에는 그림이 쓸 token도 넣는다")
    fun sendsPictures() {
        val id = "00000000-0000-4000-8000-000000000001"
        pictures.contents[id] = "GIF89a".toByteArray()
        issueReader.issue = { Issue(it, "제목", "![화면](https://github.com/user-attachments/assets/$id)", IssueAuthor("octo", "OWNER"), comments = emptyList()) }
        model.replies += reply(call("submit_plan", PLAN))

        assertNull(analyze().failureReason)
        assertEquals(PictureType.GIF, model.setup.pictures.single().type)
        assertTrue("1. https://github.com/user-attachments/assets/$id" in model.setup.message, model.setup.message)

        agent = testAgent(allowedTools = listOf("list_files"), budgetUsd = BigDecimal(22_000))
        issueReader.issue = null
        model.replies += reply(call("submit_plan", PLAN))
        assertNull(analyze().failureReason)
        issueReader.issue = { Issue(it, "제목", "![화면](https://github.com/user-attachments/assets/$id)", IssueAuthor("octo", "OWNER"), comments = emptyList()) }
        assertTrue("비용 상한" in analyze().failureReason.orEmpty())
    }

    @Test
    @DisplayName("틀린 제안은 이유를 모두 돌려주고 다시 내게 한다")
    fun rejectsWrongPlan() {
        model.replies += reply(
            call(
                "submit_plan",
                """{"summary":"나눈다","questions":[
                    {"question":"무엇으로 할까","options":["가"],"recommended":2,"reason":""},
                    {"question":"언제 할까","options":["지금","지금"],"recommended":0,"reason":"이유"}],"proposals":[
                    {"scope":"A B","instruction":" ","reason":"이유","evidence_files":["src/A.kt","../secret"],"after":1},
                    {"after":3,"instruction":"${"가".repeat(1001)}","reason":"이유","evidence_files":[]}]}""",
            ),
        )
        model.replies += reply(call("submit_plan", PLAN))

        assertEquals(1, analyze().plan?.proposals?.size)

        val problems: String = model.received[1].single().text
        listOf("1번 제안: scope는", "1번 제안: instruction이 비어", "없는 파일이다: ../secret", "2번 제안: instruction이 너무 길다(1001자)", "2번 제안: evidence_files", "모두 scope를",
            "1번 질문: options는 2개부터", "1번 질문: recommended", "1번 질문: reason이 비어", "2번 질문: options가 겹친다", "2번 질문: recommended", "1번 제안: after", "2번 제안: after")
            .forEach { assertTrue(it in problems, "$it\n$problems") }
    }

    @Test
    @DisplayName("사람이 정할 것과 작업의 순서를 함께 받는다. 질문을 빼먹으면 다시 내게 한다")
    fun readsQuestionsAndOrder() {
        val proposals = """[{"scope":"a","instruction":"A","reason":"이유","evidence_files":["src/A.kt"]},{"scope":"b","instruction":"B","reason":"이유","evidence_files":["src/A.kt"],"after":1}]"""
        model.replies += reply(call("submit_plan", """{"summary":"나눈다","proposals":$proposals}"""))
        model.replies += reply(call("submit_plan", """{"summary":"나눈다","questions":[{"question":"무엇으로 할까","options":["가\n 덧","나"],"recommended":2,"reason":"쉽다"}],"proposals":$proposals}"""))

        val plan: Plan = checkNotNull(analyze().plan)

        assertTrue("questions에는 배열을" in model.received[1].single().text)
        assertEquals("무엇으로 할까 [가 덧, 나] 2 쉽다", plan.questions.single().run { "$text $options $recommended $reason" })
        assertEquals(listOf(null, 1), plan.proposals.map { it.after })
    }

    @Test
    @DisplayName("앞서 묻고 답한 것이 있으면 이슈 뒤에 차례대로 붙이고, 다시 묻지 말고 제안에 적으라고 한다. 없으면 말하지 않는다")
    fun passesEarlierAnswers() {
        fun answered(text: String, answer: String, second: Long) = QuestionRecord(1, Question(text, listOf("가", "나"), 1, "이유"), Answer(answer, Instant.ofEpochSecond(second)))
        model.replies += reply(call("submit_plan", PLAN))
        analyze(earlier = listOf(answered("무엇으로 할까", "가", 0), answered("언제 할까", "나중에\n덧붙인 말: 관리자는 뺀다", 60)))
        assertTrue(
            model.setup.message.endsWith("# 앞서 묻고 답한 것\n\n이 이슈를 앞서 분석하며 사람에게 묻고 받은 답이다. 먼저 답한 것부터다.\n\n- 무엇으로 할까\n  답(1970-01-01T00:00:00Z): 가\n- 언제 할까\n  답(1970-01-01T00:01:00Z): 나중에\n  덧붙인 말: 관리자는 뺀다"),
            model.setup.message,
        )
        assertTrue("다시 묻지 않고" in model.setup.instructions && "나중에 사람이 쓴 이슈의 댓글" in model.setup.instructions && "제안마다 instruction에 적는다" in model.setup.instructions)

        model.replies += reply(call("submit_plan", PLAN))
        analyze()
        assertFalse("앞서 묻고 답한 것" in model.setup.message + model.setup.instructions)
    }

    @Test
    @DisplayName("같은 도구를 끝없이 부르는 모델은 어느 상한에든 닿으면 멈추고, 그때까지 쓴 것을 남긴다")
    fun stopsAtLimits() {
        model.endless = { reply(call("list_files", "{}")) }

        analyze(modelCalls = 3).let {
            assertEquals("모델 호출 상한 3번에 닿아 멈췄습니다.", it.failureReason)
            assertEquals("3 3 3", "${it.modelCalls} ${it.toolCalls} ${it.usage?.models?.single()?.inputTokens}")
        }
        analyze(toolCalls = 2).let {
            assertEquals("도구 호출 상한 2번에 닿아 멈췄습니다.", it.failureReason)
            assertEquals("3 2", "${it.modelCalls} ${it.toolCalls}")
        }
        agent = agent.copy(budgetUsd = BigDecimal("4.5"))
        analyze().let {
            assertEquals("비용 상한 4.5달러를 넘겨 멈췄습니다.", it.failureReason)
            assertEquals(5, it.modelCalls)
        }
        agent = agent.copy(budgetUsd = BigDecimal(1000), timeLimit = Duration.ofSeconds(60))
        model.onSend = { clock.now += Duration.ofSeconds(25) }
        analyze().let {
            assertEquals("제한 시간(60초)을 넘겨 멈췄습니다.", it.failureReason)
            assertEquals(3, it.modelCalls)
        }
        assertEquals(listOf(60L, 35L, 10L), model.timeouts.takeLast(3).map { it.toSeconds() })
    }

    @Test
    @DisplayName("한 번 더 부르면 예약한 금액을 넘길 수 있으면 부르지 않는다")
    fun staysWithinReservation() {
        // 답을 끝까지 채우면 16,000 token이다. 두 번 부르면 예약(6달러)을 넘긴다.
        price = ModelPrice(BigDecimal.ONE, BigDecimal(250), BigDecimal.ONE, BigDecimal.ONE)
        agent = agent.copy(budgetUsd = BigDecimal(5))
        model.endless = { ModelReply(ReplyEnding.TOOL_CALLS, listOf(call("list_files", "{}")), ModelUsage("some-model", 1, 12_000, 0, 0, null)) }

        analyze().let {
            assertEquals("비용 상한 5달러로는 모델을 더 부를 수 없어 멈췄습니다.", it.failureReason)
            assertEquals(1, it.modelCalls)
        }
        // 처음 보내는 글만으로도 넘길 수 있으면 한 번도 부르지 않는다.
        price = ModelPrice(BigDecimal.ONE, BigDecimal(1000), BigDecimal.ONE, BigDecimal.ONE)
        assertEquals(0, analyze().modelCalls)
    }

    @Test
    @DisplayName("한 답에서 많이 읽으면 합친 길이의 상한까지만 돌려준다")
    fun boundsResults() {
        snapshots.files["long.txt"] = "가".repeat(1900).plus("\n").repeat(14)
        model.replies += reply(*Array(4) { call("read_file", """{"path":"long.txt"}""") })
        model.replies += reply(call("submit_plan", PLAN))

        analyze()

        assertEquals(listOf(false, false, true, true), model.received[1].map { it.text.startsWith("오류: ") })
        assertTrue(model.received[1].sumOf { it.text.length } < 61_000)
    }

    @Test
    @DisplayName("답을 받지 못하거나 쓸 수 없는 답이면 이유를 남긴다. 쓴 양을 모르면 complete가 false다")
    fun failsWithReason() {
        val failures: Map<ReplyEnding, String> = mapOf(
            ReplyEnding.FINISHED to "제안을 내지 않고", ReplyEnding.TRUNCATED to "잘렸습니다", ReplyEnding.REFUSED to "안전 규칙", ReplyEnding.OTHER to "끝내지 못했습니다",
        )
        failures.forEach { (ending, reason) ->
            // 끝난 이유가 도구 호출이 아니면 제안이 들어 있어도 쓰지 않는다.
            model.replies += ModelReply(ending, listOf(call("submit_plan", PLAN)), usage())
            analyze().let {
                assertTrue(reason in it.failureReason!!, it.failureReason)
                assertEquals(true, it.usage?.complete)
            }
        }
        listOf(true, false).forEach { mayHaveUsed ->
            model.endless = { throw ModelCallException("이유", mayHaveUsed, RuntimeException()) }
            analyze().let {
                assertEquals("이유", it.failureReason)
                assertEquals(!mayHaveUsed, it.usage?.complete)
            }
        }
        // 이유를 모르는 오류의 메시지는 보여 주지 않는다.
        model.endless = { error("/secret/path") }
        assertEquals("이슈를 분석하는 중에 오류가 났습니다.", analyze().failureReason)
        model.endless = { throw InterruptedException() }
        assertThrows(InterruptedException::class.java) { analyze() }
    }

    private fun busy(retryAfter: Duration? = null) = ModelBusyException("바쁩니다.", retryAfter, RuntimeException())

    @Test
    @DisplayName("API가 바쁘다고 답하면 간격을 늘리며 기다렸다가 같은 결과를 다시 보낸다. API가 말한 시간은 지키고, 기다린 시간은 제한 시간에 넣지 않으며, 부른 횟수와 쓴 양에도 세지 않는다")
    fun waitsWhileBusy() {
        agent = agent.copy(timeLimit = Duration.ofSeconds(60))
        val failures: MutableList<ModelBusyException?> = mutableListOf(null, busy(), busy(Duration.ofMinutes(10)), busy())
        val sentAt: MutableList<Instant> = mutableListOf()
        model.onSend = {
            sentAt += clock.now
            failures.removeFirstOrNull()?.let { throw it }
        }
        model.replies += reply(call("read_file", """{"path":"src/A.kt"}"""))
        model.replies += reply(call("submit_plan", PLAN))

        val result: AnalysisResult = analyze()

        assertNull(result.failureReason)
        assertEquals("2 1 2 true", "${result.modelCalls} ${result.toolCalls} ${result.usage?.models?.single()?.inputTokens} ${result.usage?.complete}")
        assertEquals(listOf(1, 1, 1, 1), model.received.drop(1).map { it.size })
        // 2초, 10분, 8초를 기다렸다.
        assertEquals(listOf(2L, 600L, 8L), sentAt.drop(1).zipWithNext { a, b -> Duration.between(a, b).toSeconds() })
        assertEquals(List(5) { 60L }, model.timeouts.map { it.toSeconds() })
    }

    @Test
    @DisplayName("기다린 시간을 합쳐 한 시간이 되도록 바쁘거나 그보다 오래 기다려야 하면 실패로 끝낸다. 기다리는 동안 취소를 받으면 바로 멈춘다")
    fun givesUpWaiting() {
        model.endless = { throw busy() }
        val startedAt: Instant = clock.now
        analyze().let {
            assertEquals("바쁩니다. 60분 안에 다시 부를 수 없어 멈췄습니다.", it.failureReason)
            assertEquals("1 true", "${it.modelCalls} ${it.usage?.complete}")
        }
        val waited: Duration = Duration.between(startedAt, clock.now)
        assertTrue(waited > Duration.ofMinutes(58) && waited <= Duration.ofHours(1), waited.toString())

        model.reset()
        model.endless = { throw busy(Duration.ofMinutes(61)) }
        assertEquals("바쁩니다. 60분 안에 다시 부를 수 없어 멈췄습니다.", analyze().failureReason)
        assertEquals(1, model.received.size)

        model.reset()
        model.endless = { throw busy(Duration.ofMinutes(30)) }
        val cancelAt: Instant = clock.now + Duration.ofSeconds(100)
        assertEquals("취소를 받아 멈췄습니다.", analyze { clock.now >= cancelAt }.failureReason)
        assertEquals(cancelAt, clock.now)
    }

    @Test
    @DisplayName("기다리는 사이에 앞의 대화가 cache에서 지워졌으면 다시 보내는 값으로 어림해, 예약한 금액을 넘길 수 있으면 부르지 않는다")
    fun checksReservationAfterWait() {
        // 예약은 6달러다. 앞의 대화 10,000 token은 cache에서 읽으면 0.01달러, 새로 보내면 10달러다.
        price = ModelPrice(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal(1000))
        agent = agent.copy(budgetUsd = BigDecimal(5))
        fun run(retryAfter: Duration): AnalysisResult {
            model.reset()
            val failures: MutableList<ModelBusyException?> = mutableListOf(null, busy(retryAfter))
            model.onSend = { failures.removeFirstOrNull()?.let { throw it } }
            model.replies += ModelReply(ReplyEnding.TOOL_CALLS, listOf(call("list_files", "{}")), ModelUsage("some-model", 10_000, 0, 0, 0, null))
            model.replies += reply(call("submit_plan", PLAN))
            return analyze()
        }
        assertNull(run(Duration.ofMinutes(4)).failureReason)
        assertEquals("비용 상한 5달러로는 모델을 더 부를 수 없어 멈췄습니다.", run(Duration.ofMinutes(5)).failureReason)
    }

    @Test
    @DisplayName("cache가 지워졌는지는 쉰 시간이 아니라 마지막으로 답을 받은 때부터 본다. 바쁘다는 답을 늦게 받아도 지난 시간이다")
    fun countsTimeSinceLastReply() {
        price = ModelPrice(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal(1000))
        agent = agent.copy(budgetUsd = BigDecimal(5), timeLimit = Duration.ofHours(1))
        fun run(failures: Int): AnalysisResult {
            model.reset()
            var sent = 0
            model.onSend = {
                if (++sent in 2..failures + 1) {
                    clock.now += Duration.ofSeconds(100)
                    throw busy()
                }
            }
            model.replies += ModelReply(ReplyEnding.TOOL_CALLS, listOf(call("list_files", "{}")), ModelUsage("some-model", 10_000, 0, 0, 0, null))
            model.replies += reply(call("submit_plan", PLAN))
            return analyze()
        }
        // 100초씩 기다려 바쁘다는 답을 받고 2, 4, 8초를 쉰다. 두 번이면 206초, 세 번이면 314초다.
        assertNull(run(2).failureReason)
        assertEquals("비용 상한 5달러로는 모델을 더 부를 수 없어 멈췄습니다.", run(3).failureReason)
    }

    @Test
    @DisplayName("맡을 수 없는 이슈나 가격을 모르는 모델이면 모델을 부르지 않는다")
    fun failsBeforeModelCall() {
        agent = agent.copy(model = "unknown")
        analyze().let {
            assertTrue("ade.model-prices" in it.failureReason!!)
            assertNull(it.usage)
        }
        issueReader.association = "NONE"
        analyze().let {
            assertTrue("협업자가 아닙니다" in it.failureReason!!)
            assertNull(it.commit)
            assertNull(it.usage)
        }
        assertEquals(0, model.received.size)
    }

    private fun call(name: String, arguments: String) = ToolCall("call", name, arguments)

    private fun reply(vararg calls: ToolCall) = ModelReply(ReplyEnding.TOOL_CALLS, calls.toList(), usage())

    private fun usage() = ModelUsage("some-model", 1, 0, 0, 0, null)

    companion object {
        private const val PLAN = """{"summary":"나눈다","questions":[],"proposals":[{"scope":"a","instruction":"A를 고친다","reason":"작다","evidence_files":["src/A.kt"]}]}"""
    }
}
