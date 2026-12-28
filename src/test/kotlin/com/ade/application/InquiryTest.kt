package com.ade.application

import com.ade.MySqlTestConfiguration
import com.ade.domain.AttemptId
import com.ade.domain.FailureCause
import com.ade.domain.Inquiry
import com.ade.domain.InquiryAlreadyAnsweredException
import com.ade.domain.InquiryAnswerTooLongException
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryId
import com.ade.domain.InquiryNotFoundException
import com.ade.domain.InquiryOptionNotFoundException
import com.ade.domain.InquirySubject
import com.ade.domain.InquiryWithdrawnException
import com.ade.domain.RepositoryRef
import com.ade.domain.TaskFailure
import com.ade.domain.TaskId
import com.ade.domain.TaskMover
import com.ade.domain.TaskReader
import com.ade.domain.TaskStatus
import com.ade.testAgent
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate

// 사람에게 묻고 답을 받는 것. 작업 tsk_1이 이슈 7을 하다가 묻는다.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest
class InquiryTest(
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val answerInquiry: AnswerInquiry,
    @param:Autowired private val getOpenInquiries: GetOpenInquiries,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val taskMover: TaskMover,
    @param:Autowired private val taskReader: TaskReader,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val task = InquirySubject.OfTask(TaskId("tsk_1"))

    @BeforeEach
    fun start() {
        clean()
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @AfterEach
    fun clean() = listOf("inquiry", "task_attempt", "reply", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }

    @Test
    @DisplayName("작업이 물으면 이슈에 질문을 달고, 선택지를 고르면 그 글이 답이 되고 작업이 다시 기다린다. 같은 답을 또 보내면 그대로다")
    fun asksAndAnswers() {
        val asked: Inquiry = askTask()
        assertEquals("ASKED", status())
        assertEquals(listOf(asked.id), getOpenInquiries.execute(viewer = null).map { it.id })
        val question: String = replies().single()
        listOf("**${asked.id.label}. 답이 필요하다.**", "`/ade ${asked.id.label} 2`", "지난 토큰을 어떻게 할까?", "\n1. 모두 버린다\n2. 기한까지 둔다 (추천)", "추천하는 이유: 쓰던 사람이 끊기지 않는다")
            .forEach { assertTrue(it in question, "$it 없음:\n$question") }

        val answered: Inquiry = answerInquiry.execute(asked.id, InquiryChoice.Option(2))
        assertEquals("기한까지 둔다 2 null QUEUED", "${answered.answer?.text} ${answered.answer?.option} ${answered.answer?.by} ${status()}")
        assertEquals(emptyList<Inquiry>(), getOpenInquiries.execute(viewer = null))
        assertTrue("${asked.id.label}의 답을 받았다" in replies().last() && "2. 기한까지 둔다" in replies().last(), replies().last())

        answerInquiry.execute(asked.id, InquiryChoice.Option(2))
        answerInquiry.execute(asked.id, InquiryChoice.Text(" 기한까지 둔다 "))
        assertEquals(2, replies().size)
        val refused: InquiryAlreadyAnsweredException = assertThrows(InquiryAlreadyAnsweredException::class.java) { answerInquiry.execute(asked.id, InquiryChoice.Option(1)) }
        assertEquals("기한까지 둔다", refused.inquiry.answer?.text)
    }

    @Test
    @DisplayName("선택지에 조건을 덧붙이면 고른 번호와 함께 남고, GitHub에도 둘 다 옮긴다. 조건이 다르면 다른 답이다. 합쳐서 2000자까지다")
    fun addsCondition() {
        val asked: Inquiry = askTask()
        val head = "기한까지 둔다\n덧붙인 말: "
        assertThrows(InquiryAnswerTooLongException::class.java) { answerInquiry.execute(asked.id, InquiryChoice.Option(2, "가".repeat(2001 - head.length))) }
        assertThrows(IllegalArgumentException::class.java) { InquiryChoice.Option(2, " ") }
        assertEquals("ASKED", status())

        val answered: Inquiry = answerInquiry.execute(asked.id, InquiryChoice.Option(2, " @octo 일주일만\n로그도 "))
        assertEquals("${head}@octo 일주일만\n로그도 2 QUEUED", "${answered.answer?.text} ${answered.answer?.option} ${status()}")
        assertTrue("2. ${head}@\u200Bocto 일주일만\n로그도" in replies().last(), replies().last())
        answerInquiry.execute(asked.id, InquiryChoice.Option(2, "@octo 일주일만\n로그도"))
        listOf(InquiryChoice.Option(2), InquiryChoice.Option(2, "일주일만"), InquiryChoice.Option(1, "@octo 일주일만\n로그도")).forEach { assertThrows(InquiryAlreadyAnsweredException::class.java) { answerInquiry.execute(asked.id, it) } }

        clean()
        val next: Inquiry = askTask()
        assertEquals(2000, answerInquiry.execute(next.id, InquiryChoice.Option(2, "가".repeat(2000 - head.length))).answer?.text?.length)
    }

    @Test
    @DisplayName("없는 질문과 없는 선택지는 거절하고 질문을 그대로 둔다. 글로도 답할 수 있다")
    fun refusesUnknown() {
        val asked: Inquiry = askTask()
        assertThrows(InquiryNotFoundException::class.java) { answerInquiry.execute(InquiryId(asked.id.value + 1000), InquiryChoice.Option(1)) }
        listOf(0, 3, -1).forEach { assertThrows(InquiryOptionNotFoundException::class.java) { answerInquiry.execute(asked.id, InquiryChoice.Option(it)) } }
        assertThrows(IllegalArgumentException::class.java) { InquiryChoice.Text(" ") }
        assertEquals("ASKED", status())

        assertEquals("일주일만 둔다", answerInquiry.execute(asked.id, InquiryChoice.Text("일주일만 둔다")).answer?.text)
        assertEquals("QUEUED", status())
    }

    @Test
    @DisplayName("동시에 온 서로 다른 답 가운데 하나만 받고, 작업은 한 번만 다시 기다리고, 답도 한 번만 이슈에 단다")
    fun acceptsOneOfConcurrentAnswers() {
        val asked: Inquiry = askTask()
        val results: List<String> = concurrently((1..20).map { number -> { answerInquiry.execute(asked.id, InquiryChoice.Text("답 $number")) } })

        assertEquals(mapOf("ok" to 1, "InquiryAlreadyAnsweredException" to 19), results.groupingBy { it }.eachCount())
        assertEquals("QUEUED", status())
        assertEquals(2, replies().size)
    }

    // 답한 질문이 쌓이면 MySQL이 다른 index를 골라, 다른 작업의 열린 질문까지 잠글 수 있다.
    @Test
    @DisplayName("두 작업이 저마다 세 번째로 물은 것에 함께 답해도 서로를 기다리지 않는다")
    fun answersDifferentTasksAtOnce() {
        repeat(10) {
            clean()
            val opened: List<Inquiry> = listOf("tsk_1", "tsk_2").map { id ->
                insertTask(id, "ASKED")
                (1..3).map { number -> ask(draft(InquirySubject.OfTask(TaskId(id)), "질문 $number", emptyList())) }.last()
            }
            jdbcClient.sql("update inquiry set status = 'ANSWERED', answer = '답', closed_at = asked_at where question <> '질문 3'").update()

            assertEquals(listOf("ok", "ok"), concurrently(opened.map { { answerInquiry.execute(it.id, InquiryChoice.Text("그렇게 한다")) } }))
            assertEquals(listOf("QUEUED", "QUEUED"), jdbcClient.sql("select status from task").query(String::class.java).list())
        }
    }

    @Test
    @DisplayName("답과 취소가 함께 오면 어느 쪽이 먼저든 작업은 CANCELED로 끝나고, 취소한 뒤에 온 답은 받지 않는다")
    fun cancelsWhileAnswering() {
        repeat(10) {
            clean()
            val asked: Inquiry = askTask()
            val results: List<String> = concurrently(listOf({ answerInquiry.execute(asked.id, InquiryChoice.Option(1)) }, { cancelTask.execute(TaskId("tsk_1")) }))

            assertEquals("ok", results[1])
            assertTrue(results[0] in setOf("ok", "InquiryWithdrawnException"), results.toString())
            assertEquals("CANCELED", status())
            assertEquals(if (results[0] == "ok") "ANSWERED" else "WITHDRAWN", inquiryStatus())
        }
        assertThrows(InquiryWithdrawnException::class.java) {
            clean()
            val asked: Inquiry = askTask()
            cancelTask.execute(TaskId("tsk_1"))
            answerInquiry.execute(asked.id, InquiryChoice.Option(1))
        }
    }

    @Test
    @DisplayName("물은 작업이 다르게 끝나면 질문을 거둔다. 남은 질문이 있으면 모두 답해야 이어 간다")
    fun withdraws() {
        askTask()
        taskMover.move(taskReader.read(TaskId("tsk_1")), TaskStatus.FAILED, TaskFailure(FailureCause.RESTORED, "이유"))
        assertEquals("WITHDRAWN", inquiryStatus())
        assertEquals(emptyList<Inquiry>(), getOpenInquiries.execute(viewer = null))

        clean()
        val first: Inquiry = askTask()
        val second: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft(task, "둘째 질문", emptyList())) })
        answerInquiry.execute(first.id, InquiryChoice.Option(1))
        assertEquals("ASKED", status())
        answerInquiry.execute(second.id, InquiryChoice.Text("그렇게 한다"))
        assertEquals("QUEUED", status())
    }

    @Test
    @DisplayName("지시(GOAL)도 묻고 답을 읽는다. 번호가 없으면 이슈에 달지 않는다. 거두면 답할 수 없다")
    fun asksForGoal() {
        val goal = InquirySubject.Goal("gol_1")
        val asked: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(goal, RepositoryRef("octo/sample"), issueNumber = null, InquiryContent.of("나눌까?"))) })
        assertEquals("[] gol_1", "${replies()} ${asked.subject.id}")
        answerInquiry.execute(asked.id, InquiryChoice.Text("나눈다"))
        assertEquals("나눈다", inquiryDesk.findAll(goal).single().answer?.text)

        val again: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft(goal, "더 나눌까?", emptyList())) })
        inquiryDesk.withdraw(goal)
        assertThrows(InquiryWithdrawnException::class.java) { answerInquiry.execute(again.id, InquiryChoice.Text("응")) }
    }

    @Test
    @DisplayName("묻는 것과 작업을 멈추는 것은 함께 되거나 함께 되지 않는다. 트랜잭션 밖에서는 물을 수 없다")
    fun asksInTransaction() {
        insertTask()
        assertThrows(IllegalTransactionStateException::class.java) { inquiryDesk.ask(draft(task, "질문", emptyList())) }
        assertThrows(IllegalArgumentException::class.java) {
            transactionTemplate.executeWithoutResult {
                taskMover.move(taskReader.read(TaskId("tsk_1")), TaskStatus.ASKED)
                inquiryDesk.ask(draft(task, "질문", emptyList()))
                throw IllegalArgumentException("그 뒤에 실패했다")
            }
        }
        assertEquals("RUNNING [] []", "${status()} ${getOpenInquiries.execute(viewer = null)} ${replies()}")
    }

    @Test
    @DisplayName("모델이 쓴 긴 글은 자르고, 추천한 번호가 선택지에 없으면 추천이 없는 것으로 한다. 이모지의 가운데를 자르지 않는다")
    fun fitsContent() {
        val content: InquiryContent = InquiryContent.of("🙂".repeat(900), "배".repeat(9000), listOf("가".repeat(1000)), recommended = 2, reason = " ")
        assertEquals("1000 4000 300 null null", "${content.question.length} ${content.background?.length} ${content.options.single().length} ${content.recommended} ${content.reason}")
        assertEquals(999, InquiryContent.of("a" + "🙂".repeat(900)).question.length)

        insertTask()
        transactionTemplate.executeWithoutResult { inquiryDesk.ask(InquiryDraft(task, RepositoryRef("octo/sample"), 7, content)) }
        assertEquals(content.question, inquiryDesk.findAll(task).single().content.question)
    }

    private fun askTask(): Inquiry {
        insertTask()
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) " +
                "values ('att_1', 'tsk_1', 1, 'RUNNING', 'kotlin-backend', 'CLAUDE_CLI', 'm1', 'claude-main', 'SUBSCRIPTION', utc_timestamp(6))",
        ).update()
        return checkNotNull(
            transactionTemplate.execute {
                taskMover.move(taskReader.read(TaskId("tsk_1")), TaskStatus.ASKED)
                inquiryDesk.ask(draft(task, "지난 토큰을 어떻게 할까?", listOf("모두 버린다", "기한까지 둔다"), AttemptId("att_1")))
            },
        )
    }

    private fun draft(subject: InquirySubject, question: String, options: List<String>, attemptId: AttemptId? = null) = InquiryDraft(
        subject, RepositoryRef("octo/sample"), 7,
        InquiryContent.of(question, "토큰의 형식이 바뀐다.", options, recommended = 2, reason = "쓰던 사람이 끊기지 않는다"), attemptId,
    )

    private fun ask(draft: InquiryDraft): Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(draft) })

    private fun insertTask(id: String = "tsk_1", status: String = "RUNNING") {
        jdbcClient.sql(
            "insert into task (id, repo, issue_number, scope, agent_name, base_branch, status, created_at, updated_at) " +
                "values (:id, 'octo/sample', 7, :id, 'kotlin-backend', 'develop', :status, utc_timestamp(6), utc_timestamp(6))",
        ).param("id", id).param("status", status).update()
    }

    // 끝난 것은 ok, 거절된 것은 예외의 이름이다.
    private fun concurrently(actions: List<() -> Any>): List<String> {
        val start = CyclicBarrier(actions.size)
        return Executors.newFixedThreadPool(actions.size).use { pool ->
            pool.invokeAll(
                actions.map { action ->
                    Callable {
                        start.await()
                        runCatching { action() }.fold({ "ok" }, { it.javaClass.simpleName })
                    }
                },
            ).map { it.get() }
        }
    }

    private fun status(): String = jdbcClient.sql("select status from task where id = 'tsk_1'").query(String::class.java).single()

    private fun inquiryStatus(): String = jdbcClient.sql("select status from inquiry").query(String::class.java).single()

    private fun replies(): List<String> = jdbcClient.sql("select body from reply order by created_at").query(String::class.java).list().filterNotNull()
}
