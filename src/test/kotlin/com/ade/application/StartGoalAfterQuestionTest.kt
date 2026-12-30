package com.ade.application

import com.ade.FakeGoalConfiguration
import com.ade.FakeIssueReader
import com.ade.FakePullRequestComments
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.Goal
import com.ade.domain.Inquiry
import com.ade.domain.InquiryChoice
import com.ade.domain.InquiryContent
import com.ade.domain.InquiryDesk
import com.ade.domain.InquiryDraft
import com.ade.domain.InquiryId
import com.ade.domain.InquirySubject
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueComment
import com.ade.domain.PostedComment
import com.ade.domain.Project
import com.ade.domain.Remark
import com.ade.domain.TriageId
import com.ade.domain.Viewer
import com.ade.storage.GoalRepository
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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

// 분류 질문이 있던 이슈에서 목표를 시작할 때.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class, TestGoals::class, FakeGoalConfiguration::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.default-agent=goal-author"])
class StartGoalAfterQuestionTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val fakes: FakeGoalConfiguration,
    @param:Autowired private val issues: FakeIssueReader,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val inquiryDesk: InquiryDesk,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val transactionTemplate: TransactionTemplate,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private lateinit var project: Project

    @AfterEach
    fun clean() {
        testGoals.clean()
        listOf("needs_human_label", "issue_request", "reply", "issue_triage", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        issues.issue = null
        jdbcClient.sql("update ade_user set github_user_id = ? where id = ?").params(viewer.gitHubUserId, viewer.userId.value).update()
        jdbcClient.sql("update ade_user set github_user_id = 7 where github_user_id = -7").update()
    }

    @BeforeEach
    fun start() {
        clean()
        jdbcClient.sql("update ade_user set github_user_id = -7 where github_user_id = 7").update()
        jdbcClient.sql("update ade_user set github_user_id = 7 where id = ?").params(viewer.userId.value).update()
        fakes.reset()
        comments.reset()
        listOf("goal-author", FakeGoalConfiguration.PLANNER).forEach { registerAgent.execute(testAgent(name = it)) }
        project = testProjects.create(viewer)
    }

    @Test
    @DisplayName("질문에 번호로 답한 댓글을 읽기 전에 `/ade 목표`를 써도, 지시에 정한 내용이 들어간다")
    fun carriesUnreadAnswer() {
        ask(listOf("로그인 화면만 고칩니다.", "모든 화면을 고칩니다."))
        issues.issue = { Issue(it, "제목", "본문", AUTHOR, listOf(IssueComment("2", AUTHOR, AT))) }
        // 답하고 라벨을 뗐지만 아직 읽지 않았다(NeedsHumanKeeper).
        jdbcClient.sql("insert into needs_human_label (project_id, issue_number, cause, updated_at) values (?, 30, 'Q1', utc_timestamp(6))").param(project.id.value).update()
        requestGoal()
        assertEquals(0, goalRepository.findAll(project.id, 10).size)
        val question: Inquiry = inquiryDesk.findAll(InquirySubject.Triage(triage)).single()
        assertTrue(question.isOpen)
        inquiryDesk.answer(question.id, InquiryChoice.Option(2), "octo")
        submitIssueRequests.execute()

        val goal: Goal = goalRepository.findAll(project.id, 10).single()
        assertEquals(0, inquiryDesk.findAll(InquirySubject.Triage(triage)).count { it.isOpen })
        assertTrue("모든 화면을 고칩니다." in goal.instruction, goal.instruction)
    }

    @Test
    @DisplayName("짧은 이슈의 질문에 몇 번 답했다고 목표를 시작하지 못하게 되지 않는다")
    fun startsAfterSeveralAnswers() {
        val options: List<String> = List(4) { "선택지 $it ".padEnd(200, '가') }
        repeat(3) {
            val id = ask(options)
            inquiryDesk.answer(id, InquiryChoice.Option(1), "octo")
        }
        issues.issue = { Issue(it, "제목", "본문", AUTHOR, listOf(IssueComment("1", AUTHOR, AT))) }
        requestGoal()
        sendReplies.execute()

        assertEquals(1, goalRepository.findAll(project.id, 10).size, comments.written.last())
    }

    private val triage: TriageId = TriageId.next()

    private fun ask(options: List<String>): InquiryId {
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, attempts, created_at, started_at, kind, grade, decision, reason, finished_at) values (?, ?, 'octo/x', 30, 'octo', true, 'DONE', 1, utc_timestamp(6), utc_timestamp(6), 'BUG', 'T1', 'NEEDS_DECISION', '이유', utc_timestamp(6)) on duplicate key update status = 'DONE'")
            .params(triage.value, project.id.value).update()
        val content: InquiryContent = InquiryContent.of("어떤 방향으로 진행할지 정해 주세요.", "판단 이유: ".padEnd(500, '나'), options, 1)
        return checkNotNull(transactionTemplate.execute { inquiryDesk.ask(InquiryDraft(InquirySubject.Triage(triage), project.ref, 30, content)) }).id
    }

    private fun requestGoal() {
        comments.posted += PostedComment(30, isPullRequest = false, Remark("https://github.com/octo/x/issues/30#issuecomment-2", AUTHOR, "/ade 목표", AT.plusSeconds(60)), AT.plusSeconds(60))
        submitIssueRequests.execute()
    }

    companion object {
        private val AT: Instant = Instant.parse("2026-01-01T00:00:00Z")
        private val AUTHOR = IssueAuthor("octo", "OWNER", 7)
    }
}
