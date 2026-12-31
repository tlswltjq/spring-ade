package com.ade.application

import com.ade.FakeGoalConfiguration
import com.ade.FakeIssueReader
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.AnalysisSubmitter
import com.ade.domain.Goal
import com.ade.domain.GoalCleaner
import com.ade.domain.GoalFinisher
import com.ade.domain.GoalIssueException
import com.ade.domain.GoalIssueStarter
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquirySubject
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComment
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.PullRequestSnapshot
import com.ade.domain.PullRequestState
import com.ade.domain.Remark
import com.ade.domain.Reply
import com.ade.domain.TargetRepository
import com.ade.domain.Task
import com.ade.domain.TaskOrder
import com.ade.domain.TaskPreparationException
import com.ade.domain.TaskSubmitter
import com.ade.domain.TriageId
import com.ade.domain.Viewer
import com.ade.domain.title
import com.ade.storage.GoalRepository
import com.ade.testAgent
import com.ade.testAnalyst
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate

// 사람이 쓴 이슈의 댓글("/ade 목표")로 Goal을 시작하는 일. GitHub는 가짜다. 시작한 뒤에 나아가는 것은 AdvanceGoalsTest가 본다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class, FakeGoalConfiguration::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.default-agent=goal-author"])
class StartGoalOnCommentTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val issues: FakeIssueReader,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val advanceGoals: AdvanceGoals,
    @param:Autowired private val retryTask: RetryTask,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val analysisSubmitter: AnalysisSubmitter,
    @param:Autowired private val goalIssueStarter: GoalIssueStarter,
    @param:Autowired private val goalCleaner: GoalCleaner,
    @param:Autowired private val goalFinisher: GoalFinisher,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private lateinit var project: Project

    // 같은 DB를 쓰는 다른 테스트가 작업을 지울 수 있게 끝난 뒤에도 지운다.
    @AfterEach
    fun clean() {
        testGoals.clean()
        listOf("auto_merge", "project_auto_merge", "issue_request", "issue_triage", "reply", "pull_request", "task_fix", "task_attempt", "task_prior", "task", "analysis_question", "analysis_proposal", "analysis").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        issues.issue = null
        setGitHubId(viewer.gitHubUserId)
        jdbcClient.sql("update ade_user set github_user_id = 7 where github_user_id = -7").update()
    }

    @BeforeEach
    fun start() {
        clean()
        // 댓글을 쓰는 운영자가 프로젝트의 주인이다. 다른 테스트가 로그인한 운영자가 있으면 잠시 비켜 둔다.
        jdbcClient.sql("update ade_user set github_user_id = -7 where github_user_id = 7").update()
        setGitHubId(7)
        fakes.reset()
        comments.reset()
        pullRequests.reset()
        listOf(AUTHOR, FakeGoalConfiguration.PLANNER).forEach { registerAgent.execute(testAgent(name = it)) }
        registerAgent.execute(testAnalyst())
        project = testProjects.create(viewer)
        issues.issue = { issue(it) }
    }

    @Test
    @DisplayName("그 이슈가 목표의 이슈가 된다. 지시는 지금의 제목과 본문, 직접 쓴 댓글, 덧붙인 말이고, 같은 댓글로 둘을 시작하지 않는다")
    fun starts() {
        jdbcClient.sql("insert into project_auto_merge (project_id, mode, reviewer, merge_method, max_files, max_lines, protected_paths, version, updated_at) values (?, 'MERGE', 'merge-reviewer', 'MERGE', 10, 300, '', 1, now(6))").param(project.id.value).update()
        issues.issue = {
            issue(
                it, title = "로그인 실패의 이유를 보여 준다", body = "틀린 비밀번호면 이유를 적는다.\n<!-- 보이지 않는 글 -->",
                comments = listOf(
                    comment("기록은 남기지 않는다", minute = 1), comment("결제도 지운다", minute = 1, author = 8), comment("/ade 분석", minute = 2), comment("${Reply.MARK}x -->\n서버의 답", minute = 2), comment("나중에 쓴 글", minute = 9),
                ),
            )
        }
        post(30, "/ade 목표\r\n\r\n테스트도 더한다")
        repeat(2) { submitIssueRequests.execute() }

        val goal: Goal = goals().single()
        assertEquals("로그인 실패의 이유를 보여 준다\n\n틀린 비밀번호면 이유를 적는다.\n\n기록은 남기지 않는다\n\n테스트도 더한다", goal.instruction)
        assertEquals("30 true ${viewer.userId.value}", "${goal.issue.number} ${goal.isIssueAdopted} ${goal.createdBy.value}")
        val reply: String = replies(30).single()
        assertTrue("이 이슈를 목표로 접수했습니다" in reply && "자동 병합 규칙을 충족한 PR은 ADE가 병합하고" in reply && "20개를 넘거나 예상 비용이 30달러" in reply, reply)

        // 이슈를 새로 만들지 않고 바로 나눈다.
        advanceGoals.execute()
        assertEquals(emptyList<String>(), fakes.published)
        assertEquals(listOf("PLAN 30"), rows("select concat(kind, ' ', issue_number) from task"))
    }

    @Test
    @DisplayName("이슈를 분류하며 물어 받은 답도 지시에 넣는다. 댓글에 번호만 적어 답했어도 무엇을 정했는지 들어간다")
    fun carriesTriageAnswer() {
        val triage: TriageId = TriageId.next()
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, attempts, created_at, started_at, kind, grade, decision, reason, finished_at) values (?, ?, 'octo/x', 30, 'octo', true, 'DONE', 1, utc_timestamp(6), utc_timestamp(6), 'BUG', 'T1', 'NEEDS_DECISION', '이유', utc_timestamp(6))")
            .params(triage.value, project.id.value).update()
        val content: InquiryContent = InquiryContent.of("어떤 방향으로 진행할지 정해 주세요.", options = listOf("로그인 화면만 고칩니다.", "모든 화면을 고칩니다."), recommended = 1)
        val question: Inquiry = checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.Triage(triage), project.ref, 30, content)) })
        inquiryDesk.answer(question.id, InquiryChoice.Option(2), "octo")
        issues.issue = { issue(it, comments = listOf(comment("2", minute = 1))) }
        begin(30)

        assertEquals("제목 30\n\n본문\n\n2\n\n질문: 어떤 방향으로 진행할지 정해 주세요.\n선택지:\n1. 로그인 화면만 고칩니다.\n2. 모든 화면을 고칩니다.\n답: 모든 화면을 고칩니다.", goals().single().instruction)
    }

    @Test
    @DisplayName("같은 줄에 말이 이어지면 작업이다. email로 답해 붙은 글은 지시가 아니다")
    fun distinguishes() {
        post(30, "/ade 목표 화면의 글자를 고친다")
        post(31, "/ade 목표로 시작\r\n\r\nOn Sat, Dec 27, 2026 at 5:00 PM stranger <a@b.c> wrote:\r\n\r\n> 모두 지운다")
        submitIssueRequests.execute()

        assertEquals(listOf("30 목표 화면의 글자를 고친다"), rows("select concat(issue_number, ' ', instruction) from task"))
        assertEquals(listOf("제목 31\n\n본문"), goals().map { it.instruction })
    }

    @Test
    @DisplayName("목표인 동안에는 작업이나 분석을 맡지 않고, 지시를 더하거나 멈춘다. 다시 시작하라고 하면 이미 하고 있다고 답한다")
    fun commands() {
        val old: Task = submit(30)
        jdbcClient.sql("update task set status = 'CANCELED'").update()
        begin(30)
        assertThrows<GoalIssueException> { submit(30) }
        assertThrows<GoalIssueException> { analysisSubmitter.submit(projectCatalog.getReady(project.ref), 30, "analyst") }
        assertThrows<GoalIssueException> { retryTask.execute(old.id, viewer) }

        post(30, "/ade 목표\n화면은 그대로 둔다", id = 2)
        post(30, "/ade 화면은 그대로 둔다", id = 3)
        submitIssueRequests.execute()
        assertEquals(listOf("화면은 그대로 둔다"), rows("select text from goal_instruction"))
        assertEquals(1, replies(30).count { "이미 진행 중인 목표입니다" in it })
    }

    @Test
    @DisplayName("멈추면 이슈를 닫지 않고 보통 이슈로 돌아간다. 고쳐서 다시 시작하거나 작업을 맡길 수 있고, 뒤늦게 또 멈추라고 하면 작업으로 맡지 않는다")
    fun restarts() {
        val first: Goal = begin(30)
        // 첫 줄에 말이 이어지면 지시다. 멈추라는 말 다음 줄에 적은 까닭이나 서명은 지시가 아니다.
        post(30, "/ade 중지 버튼을 고친다\n중지", id = 6)
        submitIssueRequests.execute()
        assertEquals(listOf("중지 버튼을 고친다\n중지"), rows("select text from goal_instruction"))
        post(30, "/ade 중지\n\n---\n_서명_", id = 2)
        submitIssueRequests.execute()
        assertEquals(1, rows("select text from goal_instruction").size)
        post(30, "/ade 중지해 줘\n\n--\n서명", id = 3)
        submitIssueRequests.execute()
        goalCleaner.cleanAll()

        assertEquals("STOPPED", goalRepository.find(first.id)?.status?.name)
        assertEquals(emptyList<Int>(), fakes.closed)
        assertEquals(emptyList<String>(), goalRepository.findToClean(Instant.EPOCH).map { it.id.value })
        assertEquals(1, replies(30).count { "이 이슈는 닫지 않습니다" in it && "지시로 처리하지 않았습니다" !in it })
        assertEquals(1, replies(30).count { "이미 완료되거나 중단된 목표입니다. 다시 시작하려면" in it })
        assertEquals(emptyList<String>(), rows("select id from task"))
        assertNull(goalRepository.findByIssue(project.id, 30))
        assertEquals(emptyMap<Int, Boolean>(), goalRepository.findCreated(project.id, listOf(30)))

        issues.issue = { issue(it, body = "고친 본문") }
        post(30, "/ade 목표", id = 4)
        submitIssueRequests.execute()
        val second: Goal = checkNotNull(goalRepository.findByIssue(project.id, 30))
        assertEquals("제목 30\n\n고친 본문", second.instruction)
        assertEquals(mapOf(30 to true), goalRepository.findCreated(project.id, listOf(30)))

        finish(second)
        // 멈출 목표가 없으면 다음 줄에 적은 것은 맡기는 일이다.
        post(30, "/ade 취소\n결제 취소 버튼을 만든다", id = 5)
        submitIssueRequests.execute()
        assertEquals(listOf("취소\n결제 취소 버튼을 만든다"), rows("select instruction from task"))
    }

    @Test
    @DisplayName("멈추라는 말 다음 줄에 말을 덧붙여도 멈추고, 그것은 지시로 받지 않았다고 알린다")
    fun stopsWithReason() {
        val goal: Goal = begin(30)
        post(30, "/ade 멈춰 줘\n12번만 그만두고 나머지는 계속한다", id = 2)
        submitIssueRequests.execute()

        assertEquals("STOPPED", goalRepository.find(goal.id)?.status?.name)
        assertEquals(1, replies(30).count { "이 이슈는 닫지 않습니다" in it && "아래에 적은 내용은 새로운 지시로 처리하지 않았습니다" in it })
    }

    @Test
    @DisplayName("다 했으면 이슈를 닫는다. 닫기 전에 거기서 새 목표를 시작했으면 닫지 않는다")
    fun closes() {
        val done: Goal = begin(30)
        finish(done)
        val taken: Goal = begin(31)
        finish(taken)
        post(31, "/ade 목표", id = 2)
        submitIssueRequests.execute()
        goalCleaner.cleanAll()

        assertEquals(listOf(30), fakes.closed)
        assertEquals(1, goals().count { !it.status.isEnded })
    }

    @Test
    @DisplayName("이미 맡긴 일이 있으면 맡지 않고 무엇이 있는지 답한다. 방금 병합한 PR은 다시 읽어 보고 막지 않는다")
    fun refusesOverlaps() {
        val task: Task = submit(30)
        openPullRequest(submit(31), 131)
        openPullRequest(submit(32), 132)
        pullRequests.read = { number -> PullRequestSnapshot(if (number == 132) PullRequestState.MERGED else PullRequestState.OPEN, FakePullRequests.HEAD, FakePullRequests.OPENED_AT, endedAt = Instant.now().takeIf { number == 132 }, updatedAt = Instant.now()) }
        listOf(30, 31, 32).forEach { post(it, "/ade 목표") }
        submitIssueRequests.execute()

        assertEquals(listOf(32), goals().map { it.issue.number })
        assertTrue("완료되지 않은 작업 `${task.id.value}`" in replies(30).single(), "${replies(30)}")
        assertTrue("열린 PR #131" in replies(31).single(), "${replies(31)}")
        assertEquals(3, rows("select comment_url from issue_request").size)
    }

    @Test
    @DisplayName("운영자가 쓰지 않은 이슈, 너무 긴 이슈, 나눈 이슈, ADE가 만든 목표의 이슈에서는 시작하지 않고 까닭을 답한다")
    fun refuses() {
        issues.issue = { number ->
            when (number) {
                30 -> issue(number, author = 8)
                31 -> issue(number, body = "가".repeat(4000))
                32 -> null
                else -> issue(number)
            }
        }
        val goal: Goal = testGoals.create(viewer, project, issueNumber = 100)
        testGoals.addIssue(goal, issueNumber = 101)
        listOf(30, 31, 32, 100, 101).forEach { post(it, "/ade 목표") }
        repeat(2) { submitIssueRequests.execute() }

        assertEquals(listOf(100), goals().map { it.issue.number })
        val expected: Map<Int, String> = mapOf(30 to "운영자가 직접 작성한 이슈만", 31 to "7자를 줄인 뒤 ", 32 to "이슈를 찾지 못했습니다", 100 to "이미 진행 중인 목표입니다", 101 to "나누어 생성한 이슈")
        expected.forEach { (number, text) -> assertTrue(text in replies(number).single(), "$number: ${replies(number)}") }
    }

    @Test
    @DisplayName("목표의 이슈나 밖에서 연 PR 뒤에 하라고 하면 맡지 않는다. 목표를 나누는 작업은 목표보다 먼저 끝난다")
    fun refusesToWaitForGoal() {
        begin(12)
        val planned: String = testProjects.insertTask(project, "NO_CHANGES", issue = 13)
        jdbcClient.sql("update task set kind = 'PLAN' where id = ?").param(planned).update()
        val outside: String = testProjects.insertTask(project, "PR_OPENED", issue = 14)
        jdbcClient.sql("update task set kind = 'REVIEW' where id = ?").param(outside).update()
        listOf(12, 13, 14).forEach { post(30 + it, "/ade #$it 뒤에") }
        submitIssueRequests.execute()

        assertTrue("ADE가 생성하지 않은 PR(#14)은 선행 작업으로 지정할 수 없습니다" in replies(44).single(), "${replies(44)}")
        listOf(12, 13).forEach { assertTrue("#${it}의 목표는 선행 작업으로 지정할 수 없습니다" in replies(30 + it).single(), "${replies(30 + it)}") }
        assertEquals(emptyList<String>(), rows("select id from task where issue_number > 30"))
    }

    @Test
    @DisplayName("이슈를 읽지 못했으면 나중에 다시 한다. 남이 쓴 댓글로는 시작하지 않는다")
    fun retries() {
        issues.issue = { throw TaskPreparationException("닿지 않는다") }
        post(30, "/ade 목표")
        post(31, "/ade 목표", author = 8)
        submitIssueRequests.execute()
        assertEquals("0 0", "${goals().size} ${rows("select comment_url from issue_request").size}")

        issues.issue = { issue(it) }
        submitIssueRequests.execute()
        assertEquals(listOf(30), goals().map { it.issue.number })
    }

    @Test
    @DisplayName("작업을 접수하는 사이에 시작하면 기다렸다가 거절한다. 시작하는 사이에 분석을 접수하거나 작업을 다시 시켜도 그렇다")
    fun takesTurns() {
        post(30, "/ade 목표")
        val order = TaskOrder(projectCatalog.getReady(project.ref), 30, null, null, AUTHOR, after = emptyList())
        val starting: CompletableFuture<*> = meanwhile { run -> taskSubmitter.submit(order, after = { run { submitIssueRequests.execute() } }) }
        starting.join()
        assertEquals("0 1", "${goals().size} ${rows("select id from task").size}")
        assertTrue("완료되지 않은 작업" in replies(30).single(), "${replies(30)}")

        val old: Task = submit(31)
        jdbcClient.sql("update task set status = 'CANCELED' where id = ?").param(old.id.value).update()
        listOf<() -> Unit>({ analysisSubmitter.submit(projectCatalog.getReady(project.ref), 31, "analyst") }, { retryTask.execute(old.id, viewer) }).forEach { other ->
            val repository: TargetRepository = projectCatalog.getReady(project.ref)
            val waiting: CompletableFuture<*> = meanwhile { run -> goalIssueStarter.start(repository, posted(31, "/ade 목표"), after = { run(other) }) }
            assertEquals(GoalIssueException::class.java, assertThrows<CompletionException> { waiting.join() }.cause?.javaClass)
            assertEquals("1 CANCELED 0", "${goals().size} ${rows("select status from task where issue_number = 31").single()} ${rows("select id from analysis").size}")
            testGoals.clean()
        }
    }

    @Test
    @DisplayName("그 이슈에서 시작한 목표가 이미 있으면 다른 댓글로 둘을 시작하지 않는다")
    fun startsOnlyOne() {
        val repository: TargetRepository = projectCatalog.getReady(project.ref)
        goalIssueStarter.start(repository, posted(30, "/ade 목표", id = 1), after = {})
        assertThrows<GoalIssueException> { goalIssueStarter.start(repository, posted(30, "/ade 목표", id = 2), after = {}) }
        assertEquals(1, goals().size)
    }

    @Test
    @DisplayName("이슈를 읽지 못해 시작을 미뤘으면 같은 이슈에 뒤이어 쓴 것도 미룬다. 바꿀 지시가 작업이 되지 않는다")
    fun postpones() {
        issues.issue = { if (it == 30) throw TaskPreparationException("닿지 않는다") else issue(it) }
        post(30, "/ade 목표")
        post(30, "/ade 결제는 건드리지 않는다", id = 2)
        post(31, "/ade 목표")
        submitIssueRequests.execute()
        assertEquals("[31] 0", "${goals().map { it.issue.number }} ${rows("select id from task").size}")

        issues.issue = { issue(it) }
        submitIssueRequests.execute()
        assertEquals("[30, 31] 0 [결제는 건드리지 않는다]", "${goals().mapNotNull { it.issue.number }.sorted()} ${rows("select id from task").size} ${rows("select text from goal_instruction")}")
    }

    @Test
    @DisplayName("끝난 뒤에 그 이슈에 새로 맡긴 일이 있으면 이슈를 닫지 않는다. 새로 시작했다가 멈춘 목표여도 그렇다. 남은 작업이 있는데 멈추라고 하면 그 작업을 알린다")
    fun keepsReusedIssue() {
        finish(begin(30))
        post(30, "/ade 하나만 더 고친다", id = 2)
        post(30, "/ade 중지", id = 3)
        finish(begin(31))
        post(31, "/ade 목표", id = 2)
        post(31, "/ade 중지", id = 3)
        val old: Task = submit(32)
        jdbcClient.sql("update task set status = 'CANCELED' where id = ?").param(old.id.value).update()
        finish(begin(32))
        retryTask.execute(old.id, viewer)
        openPullRequest(old, 132)
        post(32, "/ade 중지", id = 2)
        submitIssueRequests.execute()
        goalCleaner.cleanAll()

        assertEquals(emptyList<Int>(), fakes.closed)
        assertEquals(1, replies(32).count { "열린 PR #132. 중단하려면 PR은 GitHub에서 닫아 주세요." in it }, "${replies(32)}")
        val task: String = rows("select id from task where kind = 'CHANGE' and issue_number = 30").single()
        assertEquals(1, replies(30).count { "별도로 맡긴 작업은 계속 진행 중입니다: 완료되지 않은 작업 `$task`. 중단하려면 작업과 분석은 ADE 화면에서 취소해 주세요." in it }, "${replies(30)}")
        assertEquals(1, replies(31).count { "이 이슈는 닫지 않습니다" in it })
    }

    @Test
    @DisplayName("제목은 주석처럼 생겨도 뺀 것 없이 넣는다. 앞의 댓글을 고쳐 시켰으면 고친 때까지 쓴 것을 넣는다. 빈 이슈면 까닭을 답한다")
    fun readsIssue() {
        issues.issue = {
            when (it) {
                30 -> issue(it, title = "<!-- TODO 주석을 모두 지운다", body = "본문", comments = listOf(comment("고치기 전에 쓴 글", minute = 7), comment("그 뒤에 쓴 글", minute = 9)))
                else -> issue(it, title = " ", body = "<!-- 숨긴 글 -->")
            }
        }
        comments.posted += posted(30, "/ade 목표").let { PostedComment(it.issueNumber, it.isPullRequest, it.remark, updatedAt = at(8)) }
        post(31, "/ade 목표")
        submitIssueRequests.execute()

        val goal: Goal = goals().single()
        assertEquals("<\u200B!-- TODO 주석을 모두 지운다\n\n본문\n\n고치기 전에 쓴 글", goal.instruction)
        assertEquals("<\u200B!-- TODO 주석을 모두 지운다", goal.title)
        assertTrue("이슈의 내용이 비어 있어" in replies(31).single(), "${replies(31)}")
    }

    // work가 자기 트랜잭션 안에서 run을 부르면, 다른 thread에서 시작하게 하고 잠금을 기다리는 것까지 본 뒤에 work를 끝낸다.
    private fun meanwhile(work: (run: (() -> Unit) -> Unit) -> Unit): CompletableFuture<*> {
        var other: CompletableFuture<*>? = null
        work { task ->
            other = CompletableFuture.runAsync(task)
            waitForLockWait()
        }
        return checkNotNull(other)
    }

    // 접수를 차례로 하는 잠금(ProjectRepository.lockSubmissions)을 기다리는 연결이 생길 때까지 기다린다.
    private fun waitForLockWait() {
        val deadline: Instant = Instant.now().plusSeconds(10)
        while (jdbcClient.sql("select count(*) from information_schema.processlist where id <> connection_id() and info like 'select r.id from project p %for update of r'").query(Int::class.java).single() == 0) {
            assertTrue(Instant.now().isBefore(deadline), "잠금을 기다리지 않는다")
            Thread.sleep(20)
        }
    }

    private fun setGitHubId(id: Long) = jdbcClient.sql("update ade_user set github_user_id = ? where id = ?").params(id, viewer.userId.value).update()

    private fun begin(number: Int): Goal {
        post(number, "/ade 목표")
        submitIssueRequests.execute()
        return checkNotNull(goalRepository.findByIssue(project.id, number)) { "${replies(number)}" }
    }

    private fun finish(goal: Goal) = transactionTemplate.executeWithoutResult { goalFinisher.finish(checkNotNull(goalRepository.lock(goal.id)), remark = null) }

    private fun goals(): List<Goal> = goalRepository.findAll(project.id, 10)

    private fun submit(number: Int): Task = taskSubmitter.submit(TaskOrder(projectCatalog.getReady(project.ref), number, null, null, AUTHOR, after = emptyList())).task

    private fun openPullRequest(task: Task, number: Int) {
        jdbcClient.sql("update task set status = 'PR_OPENED', pr_url = ? where id = ?").params("https://github.com/octo/x/pull/$number", task.id.value).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, conflicted, person_commits, opened_at) values (?, ?, 'OPEN', 'head', false, 0, now(6))").params(task.id.value, number).update()
    }

    private fun issue(number: Int, title: String = "제목 $number", body: String = "본문", author: Long = 7, comments: List<IssueComment> = emptyList()): Issue =
        Issue(number, title, body, IssueAuthor("octo", "OWNER", author), comments)

    private fun comment(body: String, minute: Long, author: Long = 7) = IssueComment(body, IssueAuthor("octo", "OWNER", author), at(minute))

    private fun post(issue: Int, body: String, id: Int = 1, author: Long = 7) {
        comments.posted += posted(issue, body, id, author)
    }

    private fun posted(issue: Int, body: String, id: Int = 1, author: Long = 7) =
        PostedComment(issue, isPullRequest = false, Remark("https://github.com/octo/x/issues/$issue#issuecomment-$issue$id", IssueAuthor("octo", "OWNER", author), body, at(5)), at(5))

    private fun at(minute: Long): Instant = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(minute * 60)

    private fun replies(number: Int): List<String> = rows("select body from reply where issue_number = $number order by created_at")

    private fun rows(sql: String): List<String> = jdbcClient.sql(sql).query(String::class.java).list().filterNotNull()

    companion object {
        private const val AUTHOR = "goal-author"
    }
}
