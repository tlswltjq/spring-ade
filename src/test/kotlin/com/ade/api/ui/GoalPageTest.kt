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
        listOf("reply", "submission_key", "project_auto_merge", "auto_merge", "pull_request", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        clean()
        fakes.reset()
        screens.reset()
        login.viewer = viewer
        project = projects.create(viewer)
        registerAgent.execute(testAgent(resource = "claude-main"))
    }

    @Test
    @DisplayName("프로젝트의 맨 위에 지시를 적고 Run을 누르면 그 Goal의 화면으로 간다. 같은 화면에서 두 번 눌러도 하나고, 첫 화면의 카드에도 보인다")
    fun starts() {
        val page: Page = client.get(home)
        assertTrue(page.text.indexOf("무엇을 만들까요?") in 0 until page.text.indexOf("Next steps"), page.text)
        assertTrue("추정 비용 $30까지 씁니다." in page.text && "안전한 PR은 스스로 병합하고" in page.text, page.text)
        assertFalse("공개 저장소라" in page.text || "id=\"goals\"" in page.html)
        val form = PageForm(page, "run")
        val instruction = "로그인 <b>실패</b>를 고친다\r\n이유를 보여 준다"
        val target: String = client.send(form.request(port, "instruction" to instruction)).location()
        assertEquals(target, client.send(form.request(port, "instruction" to instruction)).location())

        val goal: Page = client.get(target)
        assertEquals("로그인 <b>실패</b>를 고친다", goal.lines[1])
        assertTrue("시작했습니다." in goal.text && "이유를 보여 준다" in goal.text && "Not started" in goal.text, goal.text)
        assertFalse("<b>" in goal.html)
        client.get(home).line("로그인 <b>실패</b>를 고친다 Running Planning $0.00 방금")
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
        client.get(home).line("Run ADE가 할 일을 GitHub 이슈로 나누고, 차례로 PR을 엽니다. 공개 저장소라 여기 적은 글과")
        saveAutoMerge(halted = null)
        client.get(home).line("자동 병합이 꺼져 있습니다. PR을 직접 병합해야")
        jdbcClient.sql("delete from project_auto_merge").update()
        saveAutoMerge(halted = "PR 3을 병합한 뒤 CI가 실패했습니다.")
        val halted: Page = client.get(home)
        halted.line("문제가 생겨 자동 병합을 멈춰 두었습니다.")
        assertEquals("$home/auto-merge", halted.href("auto-merge"))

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
        page.line("Running Stop")
        page.line("Round Round 2 of 5")
        page.line("코드를 읽고 할 일을 나누고 있습니다.")
        assertTrue(page.lines.containsAll(listOf("1 of 4 issues done", "$3.20 of $30.00").map { value -> page.lines.first { value in it } }), page.text)
        val rows: List<String> = page.lines.subList(page.lines.indexOf("Issue Status PR GitHub") + 1, page.lines.indexOf("Requirements"))
        assertEquals(
            listOf("#101 이슈 1 Merged PR #11 Issue #101", "#102 이슈 2 PR #12: 자동 병합이 꺼져 있어 직접 병합해야 합니다. Needs you PR #12 Issue #102", "#103 이슈 3 검증 <i>실패</i> Failed Issue #103", "이슈 4 After #103 먼저 끝나야 할 이슈가 끝나지 않아 시작하지 않았습니다. Blocked"), rows,
        )
        assertEquals("/ui/tasks/$failed", page.href(goalRepository.findIssues(goal.id)[2].id))
        assertEquals("https://github.com/${project.repository.name}/pull/12", page.href("${second.id}-pr"))
        page.line("이유를 <i>보여</i> 준다 src/Login.kt:12 <i>이유</i>")
        assertTrue(page.text.contains("Not checked") && page.text.contains("Not yet") && page.text.contains("Met"))
        page.line("Round 1 4 issues")
        page.line("셋으로 나눴다")
        assertFalse("<i>" in page.html || "id=\"results\"" in page.html)
        // 작업의 화면에서 돌아온다. 나누는 작업은 이슈의 작업이 아니라 Plan이다.
        val plan: Page = client.get(page.href("round-2-task"))
        assertEquals("$home/goals/${goal.id.value}", plan.href("goal"))
        assertEquals(planning, page.href("round-2-task").substringAfterLast('/'))
        client.get(home).line("#100 Plan Running")
        client.get(home).line("로그인에 실패하면 이유를 보여 준다 Running 1 of 4 issues done $3.20")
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
        asked.line("로그인에 실패하면 이유를 보여 준다 Needs answer")

        val page: Page = client.get(path)
        assertTrue(page.text.indexOf("Q$question. <b>메일</b>을 무엇으로 보낼까?") in 0 until page.text.indexOf("Details"), page.text)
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
        stopped.line("Stopped")
        stopped.line("Results")
        assertFalse("id=\"stop\"" in stopped.html)

        jdbcClient.sql("update goal set status = 'DONE', note = 'CI가 없어 확인하지 못했습니다.' where id = ?").param(goal.id.value).update()
        val late: String = client.send(stop.request(port)).location()
        client.get(late).line("이미 끝난 지시입니다.")
        client.get(path).line("CI가 없어 확인하지 못했습니다.")
        assertTrue("Finished goals" in client.get(home).lines)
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
        assertTrue("Archived" in archived.text, archived.text)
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
        page.line("#101 이슈 1 Not started")
        page.line("#102 이슈 2 Failed")
    }

    @Test
    @DisplayName("상한에 닿았는데 질문을 거뒀으면 그 이유를 보여 준다")
    fun showsNote() {
        val goal: Goal = goals.create(viewer, project, status = GoalStatus.LIMITED, round = 5)
        jdbcClient.sql("update goal set note = '정해 둔 비용을 거의 다 썼습니다.'").update()
        val page: Page = client.get("$home/goals/${goal.id.value}")
        page.line("Limit reached")
        page.line("정해 둔 비용을 거의 다 썼습니다.")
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
        assertTrue("Goal에 남은 일을 살펴보고 끝났습니다" in planned.text, planned.text)
        assertFalse("PR" in planned.text || "No changes" in planned.text, planned.text)

        val failed: String = projects.insertTask(project, "FAILED", issue = 101)
        jdbcClient.sql("update task set goal_id = ? where id = ?").params(goal.id.value, failed).update()
        assertTrue("Goal이 진행 중이면 누르지 않아도 스스로 다시 하거나 Goal의 화면에서 묻습니다." in client.get("/ui/tasks/$failed").text)
        jdbcClient.sql("update project set state = 'PAUSED' where id = ?").param(project.id.value).update()
        assertFalse("스스로 다시 하거나" in client.get("/ui/tasks/$failed").text)
    }

    @Test
    @DisplayName("이슈로 나누는 작업은 Goal이 그 결과를 기다리는 동안만 다시 맡길 수 있다. 아니면 Retry를 보여 주지 않는다")
    fun hidesUselessRetry() {
        val goal: Goal = goals.create(viewer, project, round = 1)
        val plan: String = round(goal, 1, outcome = null, summary = null, status = "FAILED")
        val waiting: Page = client.get("/ui/tasks/$plan")
        assertTrue("id=\"retry\"" in waiting.html, waiting.text)

        client.send(PageForm(client.get("$home/goals/${goal.id.value}"), "stop").request(port))
        val stopped: Page = client.get("/ui/tasks/$plan")
        assertFalse("id=\"retry\"" in stopped.html, stopped.text)
        assertFalse("Retry를" in stopped.text, stopped.text)
        stopped.line("Goal이 끝났거나 다음으로 넘어가 다시 하지 않습니다.")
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

    private fun ask(goal: Goal, question: String, options: List<String> = listOf("SES", "SMTP")): Long = checkNotNull(
        transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.Goal(goal.id.value), project.ref, goal.issue.number, InquiryContent.of(question, "코드에 없다", options, 1, "이미 쓴다"))) },
    ).id.value

    private fun saveAutoMerge(halted: String?) = jdbcClient.sql(
        "insert into project_auto_merge (project_id, enabled, merge_method, max_files, max_lines, protected_paths, version, halted_reason, updated_at) values (?, false, 'MERGE', 10, 300, '', 1, ?, now(6))",
    ).param(1, project.id.value).param(2, halted).update()
}
