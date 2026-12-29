package com.ade.api.ui

import com.ade.FakeGoalConfiguration
import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.Goal
import com.ade.domain.GoalFinding
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalOutcome
import com.ade.domain.GoalRound
import com.ade.domain.GoalObstacle
import com.ade.domain.GoalStatus
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquirySubject
import com.ade.domain.Project
import com.ade.domain.TaskId
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.testAgent
import java.math.BigDecimal
import java.time.Instant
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
import org.springframework.transaction.support.TransactionTemplate

// 지시 하나를 적어 시작하고, 보고, 답하고, 멈추는 화면. JavaScript 없는 browser처럼 form만 보낸다. Goal을 옮기는 것은 하지 않고 행을 바로 만든다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, TestGoals::class, FakeProjectScreens::class, FakeGoalConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class GoalPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val login: TestLogin,
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val goals: TestGoals,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val screens: FakeProjectScreens,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
) {
    private val client = PageClient(port)
    private val viewer: Viewer = projects.viewer()
    private lateinit var project: Project
    private val home: String get() = "/ui/projects/${project.id.value}"

    @AfterEach
    fun clean() {
        goals.clean()
        listOf("check_progress", "attempt_activity", "task_attempt", "reply", "submission_key", "project_auto_merge", "auto_merge", "pull_request", "task_prior", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        clean()
        fakes.reset()
        screens.reset()
        login.viewer = viewer
        project = projects.create(viewer)
        registerAgent.execute(testAgent())
    }

    @Test
    @DisplayName("프로젝트의 맨 위에 지시를 적고 시작을 누르면 그 Goal의 화면으로 간다. 같은 화면에서 두 번 눌러도 하나고, 첫 화면의 카드에도 보인다")
    fun starts() {
        val page: Page = client.get(home)
        assertTrue(page.text.indexOf("무엇을 만들까요?") in 0 until page.text.indexOf("다음 단계"), page.text)
        assertTrue("예상 비용 $30까지 사용합니다." in page.text && "안전한 PR은 자동 병합하고" in page.text, page.text)
        assertFalse("공개 저장소라" in page.text || "id=\"goals\"" in page.html)
        val form = PageForm(page, "run")
        val instruction = "로그인 <b>실패</b>를 고친다\r\n이유를 보여 준다"
        val target: String = client.send(form.request(port, "instruction" to instruction)).location()
        assertEquals(target, client.send(form.request(port, "instruction" to instruction)).location())

        val goal: Page = client.get(target)
        assertEquals("로그인 <b>실패</b>를 고친다", goal.lines[1])
        assertTrue("시작했습니다." in goal.text && "이유를 보여 준다" in goal.text && "시작 전" in goal.text, goal.text)
        assertFalse("<b>" in goal.html)
        client.get(home).line("로그인 <b>실패</b>를 고친다 실행 중 계획 중 $0.00 방금")
        val cards: Page = client.get("/ui/projects")
        assertEquals(target, cards.href("${project.id.value}-goal"))
        // 두 줄까지만 보이는 칸(line) 밖에 있어야 제목이 길어도 단계가 보인다.
        assertFalse(Regex("<p class=\"line\">[^\n]*badge").containsMatchIn(cards.html), cards.html)
    }

    @Test
    @DisplayName("시작하지 못하면 적은 것을 두고 이유를 보여 준다. 고쳐서 다시 누르면 시작한다")
    fun keepsTyped() {
        val form = PageForm(client.get(home), "run")
        val empty: Page = client.send(form.request(port, "instruction" to "  "))
        assertEquals(400, empty.response.statusCode())
        empty.line("무엇을 만들지 4000자까지 적습니다.")
        assertFalse("refresh.js" in empty.html)

        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val paused: Page = client.send(form.request(port, "instruction" to "고친다 </textarea><b>"))
        assertEquals(409, paused.response.statusCode())
        assertFalse("<b>" in paused.html)
        assertTrue(PageForm(paused, "run").isDisabled)
        assertEquals("고친다 </textarea><b>", PageForm(paused, "run").fields["instruction"])
        assertFalse("id=\"run\"" in client.get(home).html)
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()

        client.send(form.request(port, "instruction" to "첫째")).location()
        // 이미 쓴 key로 다른 것을 보냈으면 한 번 더 눌러 시작한다.
        val reused: Page = client.send(form.request(port, "instruction" to "둘째"))
        assertEquals(409, reused.response.statusCode())
        reused.line("이 화면에서 이미 다른 내용으로 시작했습니다.")
        client.send(PageForm(reused, "run").request(port)).location()
        assertEquals(2, goalRepository.findAll(project.id, 9).size)
    }

    @Test
    @DisplayName("누르기 전에 무엇이 일어나는지 적는다. 공개 저장소인지, 자동 병합이 꺼졌거나 멈췄는지, 맡을 에이전트가 있는지에 따라 다르다")
    fun explainsBeforeRun() {
        jdbcClient.sql("update github_repository set is_private = false where id = ?").param(project.repository.id).update()
        client.get(home).line("시작 ADE가 할 일을 GitHub 이슈로 나누고, 차례로 PR을 엽니다. 공개 저장소라 여기 적은 글과")
        saveAutoMerge(halted = null)
        client.get(home).line("자동 병합이 꺼져 있습니다. PR을 직접 병합해야")
        jdbcClient.sql("delete from project_auto_merge").update()
        saveAutoMerge(halted = "PR #3 병합 뒤 CI가 실패했습니다.")
        val halted: Page = client.get(home)
        halted.line("문제가 생겨 자동 병합을 멈춰 두었습니다.")
        assertEquals("$home/auto-merge", halted.href("auto-merge"))

        // 백업에서 되살린 뒤에는 그전에 있던 프로젝트의 자동 병합을 켜지 않는다.
        jdbcClient.sql("delete from project_auto_merge").update()
        client.get(home).line("안전한 PR은 자동 병합하고")
        jdbcClient.sql("insert into restoration (restored_at, settled_at) values (utc_timestamp(6) + interval 1 second, utc_timestamp(6))").update()
        try {
            client.get(home).line("자동 병합이 꺼져 있습니다. PR을 직접 병합해야")
        } finally {
            jdbcClient.sql("delete from restoration").update()
        }

        listOf("agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
        assertTrue(PageForm(client.get(home), "run").isDisabled)
    }

    @Test
    @DisplayName("하는 동안 나눈 이슈를 차례대로, 단계와 PR, 앞의 이슈, 실패한 이유와 함께 보여 준다. 요구 사항과 바퀴의 글은 agent의 말이라 글자로만 보인다")
    fun showsProgress() {
        val goal: Goal = goals.create(viewer, project, requirements = listOf("이유를 <i>보여</i> 준다", "잠금을 알린다", "기록을 남긴다"), round = 2)
        fakes.spentUsd = BigDecimal("3.2")
        saveAutoMerge(halted = null)
        round(goal, 1, GoalOutcome.ISSUES, "셋으로 나눴다", listOf(GoalFinding(1, true, listOf("src/Login.kt:12 <i>이유</i>")), GoalFinding(2, false, listOf("아직 없다"))))
        val planning: String = round(goal, 2, outcome = null, summary = null, status = "RUNNING")
        issue(goal, 1, "MERGED")
        val second: GoalIssue = issue(goal, 2, "OPEN", after = 1)
        val failed: String = projects.insertTask(project, "FAILED", issue = 103)
        jdbcClient.sql("update task set goal_id = ?, failure_reason = '검증 <i>실패</i>' where id = ?").params(goal.id.value, failed).update()
        goals.addIssue(goal, number = 3, taskId = failed)
        goals.addIssue(goal, number = 4, after = 3, issueNumber = null)

        val page: Page = client.get("$home/goals/${goal.id.value}")

        assertEquals("로그인에 실패하면 이유를 보여 준다", page.lines[1])
        page.line("실행 중 중지")
        page.line("회차 2차 / 최대 5차")
        page.line("코드를 읽고 할 일을 나누고 있습니다.")
        assertTrue(page.lines.containsAll(listOf("이슈 4개 중 1개 완료", "$3.20 / 최대 $30.00").map { value -> page.lines.first { value in it } }), page.text)
        assertTrue("<rect class=\"fill\" width=\"25\" height=\"1\"" in page.html, page.html)
        val rows: List<String> = page.lines.subList(page.lines.indexOf("이슈 상태 PR GitHub") + 1, page.lines.indexOf("완료 조건"))
        assertEquals(
            listOf("#101 이슈 1 병합됨 PR #11 이슈 #101", "#102 이슈 2 PR #12: 자동 병합이 꺼져 있어 직접 병합해야 합니다. 확인 필요 PR #12 이슈 #102", "#103 이슈 3 검증 <i>실패</i> 실패 이슈 #103", "이슈 4 앞 이슈 #103 선행 이슈가 완료되지 않아 시작하지 않았습니다. 막힘"), rows,
        )
        assertEquals("/ui/tasks/$failed", page.href(failed))
        assertEquals("https://github.com/${project.repository.name}/pull/12", page.href("${second.taskId?.value}-pr"))
        page.line("이유를 <i>보여</i> 준다 src/Login.kt:12 <i>이유</i>")
        assertTrue(page.text.contains("미확인") && page.text.contains("미충족") && "충족" in page.lines)
        page.line("1차 이슈 4개")
        page.line("셋으로 나눴다")
        assertFalse("<i>" in page.html || "id=\"results\"" in page.html)
        // 작업의 화면에서 돌아온다. 나누는 작업은 이슈의 작업이 아니라 계획이다.
        val plan: Page = client.get(page.href("round-2-task"))
        assertEquals("$home/goals/${goal.id.value}", plan.href("goal"))
        assertEquals(planning, page.href("round-2-task").substringAfterLast('/'))
        client.get(home).line("#100 계획 실행 중")
        client.get(home).line("로그인에 실패하면 이유를 보여 준다 실행 중 이슈 4개 중 1개 완료 $3.20")
    }

    @Test
    @DisplayName("물으면 맨 위에 질문이 있고, 거기서 답하면 그 화면으로 돌아온다. 질문의 화면에서도 Goal로 간다")
    fun answers() {
        val goal: Goal = goals.create(viewer, project, status = GoalStatus.ASKING, round = 1)
        val question: Long = ask(goal, "<b>메일</b>을 무엇으로 보낼까?")
        val path = "$home/goals/${goal.id.value}"
        assertEquals(path, client.get("/ui/inquiries/$question").href("goal"))
        assertEquals(path, client.get("/ui/inbox").href("inquiry-$question-goal"))
        val asked: Page = client.get(home)
        assertTrue("class=\"waiting\"" in asked.html)
        asked.line("로그인에 실패하면 이유를 보여 준다 답변 필요")

        val page: Page = client.get(path)
        assertTrue(page.text.indexOf("Q$question. <b>메일</b>을 무엇으로 보낼까?") in 0 until page.text.indexOf("상세 정보"), page.text)
        assertFalse("<b>" in page.html)
        val form = PageForm(page, "inquiry-$question-send")
        val rejected: Page = client.send(form.request(port, "option" to "other"))
        assertEquals(400, rejected.response.statusCode())
        assertEquals(path, client.send(PageForm(rejected, "inquiry-$question-send").request(port, "option" to "2")).location())
        val answered: Page = client.get(path)
        assertFalse("inquiry-$question-send" in answered.html)
        answered.line("답: SMTP")
        // 멈추는 선택지에 덧붙인 조건은 따르지 않는다고 보내기 전에 적는다.
        assertFalse("덧붙인 조건은 따르지 않습니다." in page.text)
        val limit: Long = ask(goal, "더 쓸까?", listOf("더 쓴다", GoalObstacle.STOP))
        assertTrue("멈추거나 끝내는 선택지에 덧붙인 조건은 따르지 않습니다." in client.get("/ui/inquiries/$limit").text)
    }

    @Test
    @DisplayName("멈추면 작업을 취소하고 결과를 보여 준다. 끝난 것에는 멈추는 버튼이 없고, 늦게 누르면 이유를 보여 준다")
    fun stops() {
        val goal: Goal = goals.create(viewer, project, round = 1)
        issue(goal, 1, "MERGED")
        val task: String = projects.insertTask(project, "QUEUED", issue = 102)
        jdbcClient.sql("update task set goal_id = ? where id = ?").params(goal.id.value, task).update()
        goals.addIssue(goal, number = 2, taskId = task)
        val path = "$home/goals/${goal.id.value}"
        val stop = PageForm(client.get(path), "stop")
        assertEquals(path, client.send(stop.request(port)).location())
        assertEquals("CANCELED", jdbcClient.sql("select status from task where id = ?").param(task).query(String::class.java).single())
        val stopped: Page = client.get(path)
        stopped.line("중지됨")
        stopped.line("결과")
        assertFalse("id=\"stop\"" in stopped.html)

        jdbcClient.sql("update goal set status = 'DONE', note = 'CI가 없어 확인하지 못했습니다.' where id = ?").param(goal.id.value).update()
        val late: String = client.send(stop.request(port)).location()
        client.get(late).line("이미 끝난 목표입니다.")
        client.get(path).line("CI가 없어 확인하지 못했습니다.")
        assertTrue("끝난 목표" in client.get(home).lines)
    }

    @Test
    @DisplayName("내 답변은 지시가 물은 것과 그 작업이 물은 것 가운데 답한 것을 센다. 기다리는 것과 다른 지시의 것은 세지 않는다")
    fun countsAnswers() {
        val goal: Goal = goals.create(viewer, project, status = GoalStatus.DONE, round = 1)
        ask(goal, "메일을 무엇으로 보낼까?")
        goals.answer(goal, "SES")
        ask(goal, "언제 보낼까?")
        val task: TaskId = checkNotNull(issue(goal, 1, "MERGED").taskId)
        listOf("연체료는 하루에 몇 원인가요?", "상한이 있나요?").forEach { answerTask(task, it) }
        transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.OfTask(task), project.ref, 101, InquiryContent.of("언제부터 세나요?", null, emptyList(), null, null))) }
        // 다른 지시가 답받은 것.
        val other: Goal = goals.create(viewer, project, status = GoalStatus.DONE, issueNumber = 200)
        ask(other, "이름을 무엇으로 할까?")
        goals.answer(other, "SMTP")

        assertTrue("내 답변 3" in client.get("$home/goals/${goal.id.value}").lines)
        assertTrue("내 답변 1" in client.get("$home/goals/${other.id.value}").lines)
    }

    @Test
    @DisplayName("답한 뒤 반영하기 전에는 물은 글을 다시 보여 주지 않는다. 프로젝트를 멈췄으면 답할 질문이 있어도 움직이지 않는다고 알린다")
    fun explainsWaiting() {
        val goal: Goal = goals.create(viewer, project, status = GoalStatus.ASKING, round = 1)
        val question: Long = ask(goal, "메일을 무엇으로 보낼까?")
        jdbcClient.sql("update goal set note = '메일을 무엇으로 보낼까?'").update()
        val path = "$home/goals/${goal.id.value}"
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val paused: Page = client.get(path)
        paused.line("프로젝트를 멈춰 두었습니다. 다시 시작하면 이어서 합니다.")
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()

        client.send(PageForm(paused, "inquiry-$question-send").request(port, "option" to "2")).location()
        val answered: Page = client.get(path)
        answered.line("답을 받았습니다. 곧 반영합니다.")
        assertFalse("메일을 무엇으로 보낼까?" in answered.lines, answered.text)

        val fresh: Goal = goals.create(viewer, project)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        val waiting: Page = client.get("$home/goals/${fresh.id.value}")
        waiting.line("프로젝트를 멈춰 두었습니다. 다시 시작하면 이어서 합니다.")
        assertFalse("곧 GitHub 이슈를" in waiting.text, waiting.text)
        assertFalse("직접 병합해야" in waiting.text, waiting.text)

        jdbcClient.sql("update project set state = 'ARCHIVED' where id = ?").param(project.id.value).update()
        val archived: Page = client.get("/ui/projects")
        assertTrue("보관됨" in archived.text, archived.text)
        assertFalse("로그인에 실패하면" in archived.text, archived.text)
    }

    @Test
    @DisplayName("멈춘 Goal의 하지 않은 이슈는 기다리는 것도, 다시 하는 것도 아니다")
    fun showsLeftovers() {
        val goal: Goal = goals.create(viewer, project, status = GoalStatus.STOPPED, round = 1)
        goals.addIssue(goal, number = 1)
        val failed: String = projects.insertTask(project, "FAILED", issue = 102)
        jdbcClient.sql("update task set goal_id = ?, failure_cause = 'PUSH_FAILED' where id = ?").params(goal.id.value, failed).update()
        goals.addIssue(goal, number = 2, taskId = failed)
        val page: Page = client.get("$home/goals/${goal.id.value}")
        page.line("#101 이슈 1 시작 안 함")
        page.line("#102 이슈 2 실패")
    }

    @Test
    @DisplayName("목표의 화면에서 지시를 더한다. 언제 누가 더했고 반영했는지 보이고, 끝난 목표에는 더하는 칸이 없다")
    fun revises() {
        val goal: Goal = goals.create(viewer, project, round = 1)
        goals.addIssue(goal, number = 1, status = GoalIssueStatus.WITHDRAWN)
        val href = "$home/goals/${goal.id.value}"
        assertEquals(href, client.send(PageForm(client.get(href), "revise-send").request(port, "instruction" to "<b>기록</b>은 뺀다\r\n버튼을 넣는다")).location())
        val page: Page = client.get(href)
        assertFalse("<b>" in page.html)
        assertTrue("더한 지시, ${viewer.login} , 방금" in page.text && "<b>기록</b>은 뺀다" in page.text && "반영 중" in page.text && "바뀐 지시에 맞추고 있습니다." in page.text, page.text)
        assertTrue("제외됨" in page.text && "계획 중" in page.text, page.text)
        goalRepository.markInstructionsSeen(goal.id, 2)
        assertTrue("2차에 반영" in client.get(href).text)

        val form = PageForm(page, "revise-send")
        assertTrue("error=ADE-083" in client.send(form.request(port, "instruction" to "  ")).location())
        client.send(PageForm(page, "stop").request(port))
        assertFalse("id=\"revise\"" in client.get(href).html)
        assertTrue("error=ADE-082" in client.send(form.request(port, "instruction" to "늦었다")).location())
    }

    @Test
    @DisplayName("상한에 닿았는데 질문을 거뒀으면 그 이유를 보여 준다")
    fun showsNote() {
        val goal: Goal = goals.create(viewer, project, status = GoalStatus.LIMITED, round = 5)
        jdbcClient.sql("update goal set note = '정해 둔 비용을 거의 다 썼습니다.'").update()
        val page: Page = client.get("$home/goals/${goal.id.value}")
        page.line("한도 도달")
        page.line("정해 둔 비용을 거의 다 썼습니다.")
    }

    @Test
    @DisplayName("agent가 도는 이슈와 나누는 작업에 마지막으로 한 일을, 검증하는 이슈에 몇 번째인지를 보여 준다. 긴 명령은 때가 보이게 줄이고, 돌지 않는 것에는 없다")
    fun showsActivity() {
        val goal: Goal = goals.create(viewer, project, round = 1)
        saveAutoMerge(halted = null)
        val plan: String = round(goal, 1, outcome = null, summary = null, status = "RUNNING")
        val running: String = projects.insertTask(project, "RUNNING", issue = 101)
        val checking: String = projects.insertTask(project, "RUNNING", issue = 102)
        listOf(running, checking).forEachIndexed { index, task -> goals.addIssue(goal, number = index + 1, taskId = task) }
        activity(plan, "RUNNING", "READ", "docs/<b>a</b>.md")
        activity(running, "RUNNING", "COMMAND", "./gradlew test " + "x".repeat(150))
        activity(checking, "SUCCEEDED", "READ", "done.kt")
        jdbcClient.sql("insert into check_progress values (?, 3, 7, 'order', utc_timestamp(6) - interval 190 second)").param(checking.replace("tsk_", "att_")).update()

        val page: Page = client.get("$home/goals/${goal.id.value}")

        assertEquals("마지막으로 한 일: docs/<b>a</b>.md 읽기, 3분 전 (지금까지 5번)", page.line("마지막으로"))
        assertEquals("#101 이슈 1 ./gradlew test ${"x".repeat(45)}… 실행, 3분 전 (지금까지 5번) 실행 중 이슈 #101", page.line("#101"))
        assertEquals("#102 이슈 2 검증 7개 중 3번째 (3분 전 시작) order 실행 중 이슈 #102", page.line("#102"))
        assertFalse("<b>" in page.html)
        assertTrue("docs/<b>a</b>.md 읽기, 3분 전" in client.get("/ui/tasks/$plan").text)
    }

    @Test
    @DisplayName("다른 사람의 Goal과 다른 프로젝트의 Goal은 없는 것과 같다")
    fun hidesOthers() {
        val goal: Goal = goals.create(viewer, project)
        val stop = PageForm(client.get("$home/goals/${goal.id.value}"), "stop")
        val run = PageForm(client.get(home), "run")
        assertEquals(404, client.get("/ui/projects/${projects.create(viewer).id.value}/goals/${goal.id.value}").response.statusCode())
        assertEquals(404, client.get("$home/goals/gol_none").response.statusCode())
        login.viewer = projects.viewer()
        assertEquals(listOf(404, 404, 404), listOf(client.get("$home/goals/${goal.id.value}"), client.send(stop.request(port)), client.send(run.request(port, "instruction" to "고친다"))).map { it.response.statusCode() })
        assertEquals(GoalStatus.ACTIVE, goalRepository.find(goal.id)?.status)
    }

    @Test
    @DisplayName("Goal의 작업은 자기 화면에서 Goal로 가고, 나누는 작업은 PR을 연다고 하지 않는다. 실패해도 Goal이 이어 간다고 알린다")
    fun linksTasksToGoal() {
        val goal: Goal = goals.create(viewer, project, round = 1)
        val planned: Page = client.get("/ui/tasks/${round(goal, 1, GoalOutcome.ISSUES, "하나로 나눴다")}")
        assertEquals("/ui/projects/${project.id.value}/goals/${goal.id.value}", planned.href("goal"))
        assertTrue("목표에 남은 일을 살펴보고 끝났습니다" in planned.text, planned.text)
        assertFalse("PR" in planned.text || "변경 없음" in planned.text, planned.text)

        val failed: String = projects.insertTask(project, "FAILED", issue = 101)
        jdbcClient.sql("update task set goal_id = ? where id = ?").params(goal.id.value, failed).update()
        goals.addIssue(goal, 101, taskId = failed)
        assertTrue("목표가 진행 중이면 누르지 않아도 자동으로 다시 진행하거나 목표 화면에서 확인을 요청합니다." in client.get("/ui/tasks/$failed").text)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        assertFalse("자동으로 다시 진행하거나" in client.get("/ui/tasks/$failed").text)
    }

    @Test
    @DisplayName("이슈로 나누는 작업은 Goal이 그 결과를 기다리는 동안만 다시 맡길 수 있다. 아니면 다시 시도를 보여 주지 않는다")
    fun hidesUselessRetry() {
        val goal: Goal = goals.create(viewer, project, round = 1)
        val plan: String = round(goal, 1, outcome = null, summary = null, status = "FAILED")
        val waiting: Page = client.get("/ui/tasks/$plan")
        assertTrue("id=\"retry\"" in waiting.html, waiting.text)

        client.send(PageForm(client.get("$home/goals/${goal.id.value}"), "stop").request(port))
        val stopped: Page = client.get("/ui/tasks/$plan")
        assertFalse("id=\"retry\"" in stopped.html, stopped.text)
        assertFalse("다시 시도" in stopped.text, stopped.text)
        stopped.line("목표가 끝났거나 다음 회차로 넘어가 다시 하지 않습니다.")
        assertTrue("ADE-006" in client.send(PageForm(waiting, "retry").request(port)).location())
    }

    private fun Page.location(): String = response.headers().firstValue("Location").orElseThrow { AssertionError("${response.statusCode()} $text") }.removePrefix("http://127.0.0.1:$port")

    // 나누는 작업까지 만들고 그 id를 돌려준다.
    private fun round(goal: Goal, number: Int, outcome: GoalOutcome?, summary: String?, findings: List<GoalFinding> = emptyList(), status: String = "NO_CHANGES"): String {
        val task: String = projects.insertTask(project, status, issue = 100)
        jdbcClient.sql("update task set kind = 'PLAN', scope = 'goal-plan', goal_id = ? where id = ?").params(goal.id.value, task).update()
        val now: Instant = Instant.now()
        goalRepository.appendRound(GoalRound(goal.id, number, TaskId(task), outcome, summary, findings, "c0ffee", now, now.takeIf { outcome != null }, closedAt = null))
        return task
    }

    // PR을 연 이슈. PR의 번호는 이슈의 number에 10을 더한 것이다.
    private fun issue(goal: Goal, number: Int, pullRequest: String, after: Int? = null): GoalIssue {
        val task: String = projects.insertTask(project, "PR_OPENED", issue = 100 + number)
        jdbcClient.sql("update task set goal_id = ? where id = ?").params(goal.id.value, task).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values (:id, :number, :state, 0, now(6), if(:state = 'OPEN', null, now(6)))")
            .param("id", task).param("number", 10 + number).param("state", pullRequest).update()
        return goals.addIssue(goal, number = number, after = after, taskId = task, status = if (pullRequest == "MERGED") GoalIssueStatus.DONE else GoalIssueStatus.OPEN)
    }

    // 그 작업의 시도와, 3분 전에 한 일.
    private fun activity(task: String, status: String, kind: String, target: String) {
        val attempt: String = task.replace("tsk_", "att_")
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at) " +
                "values (?, ?, 1, ?, 'a', 'CLAUDE_CLI', 'm', 'claude-main', 'SUBSCRIPTION', utc_timestamp(6), if(? = 'RUNNING', null, utc_timestamp(6)))",
        ).params(attempt, task, status, status).update()
        jdbcClient.sql("insert into attempt_activity values (?, ?, ?, 5, utc_timestamp(6) - interval 190 second)").params(attempt, kind, target).update()
    }

    private fun ask(goal: Goal, question: String, options: List<String> = listOf("SES", "SMTP")): Long = checkNotNull(
        transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.Goal(goal.id.value), project.ref, goal.issue.number, InquiryContent.of(question, "코드에 없다", options, 1, "이미 쓴다"))) },
    ).id.value

    // 작업이 묻고 사람이 답한 질문 하나. 작업의 상태는 바꾸지 않는다.
    private fun answerTask(task: TaskId, question: String) = jdbcClient.sql(
        "insert into inquiry (subject_kind, subject_id, repo, project_id, question, options, status, answer, asked_at, closed_at) values ('TASK', ?, ?, ?, ?, '[]', 'ANSWERED', '하루 100원', now(6), now(6))",
    ).params(task.value, project.repository.name, project.id.value, question).update()

    private fun saveAutoMerge(halted: String?) = jdbcClient.sql(
        "insert into project_auto_merge (project_id, enabled, merge_method, max_files, max_lines, protected_paths, version, halted_reason, updated_at) values (?, false, 'MERGE', 10, 300, '', 1, ?, now(6))",
    ).param(1, project.id.value).param(2, halted).update()
}
