package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakeCheckRunner
import com.ade.FakePullRequestComments
import com.ade.FakePullRequests
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentQuestion
import com.ade.domain.AgentResult
import com.ade.domain.ApprovedText
import com.ade.domain.AssignmentId
import com.ade.domain.IssueAssignment
import com.ade.domain.IssueTitles
import com.ade.domain.Project
import com.ade.domain.ProjectCatalog
import com.ade.domain.TaskId
import com.ade.domain.TaskOrder
import com.ade.domain.TaskSubmitter
import com.ade.domain.Viewer
import com.ade.storage.IssueAssignmentRepository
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

// `ade` 라벨로 시작한 작업의 PR과 이슈에 다는 댓글. agent와 GitHub는 가짜다. 서버는 AutoMergeTest와 함께 쓴다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class, TestProjects::class, TestLogin::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7", "ade.worker.enabled=true", "ade.worker.initial-delay=1h", "ade.worker.outage-limit=2s"])
class AssignedTaskTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val taskSubmitter: TaskSubmitter,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val cancelTask: CancelTask,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val issueAssignmentRepository: IssueAssignmentRepository,
    @param:Autowired private val issueTitles: IssueTitles,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val checkRunner: FakeCheckRunner,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val pullRequests: FakePullRequests,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private lateinit var project: Project

    @AfterEach
    fun clean() {
        listOf("issue_assignment", "issue_title", "auto_merge", "inquiry", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task")
            .forEach { jdbcClient.sql("delete from $it").update() }
    }

    @BeforeEach
    fun reset() {
        clean()
        jdbcClient.sql("update project set state = 'ARCHIVED'").update()
        agentRunner.reset()
        checkRunner.reset()
        workspaceManager.reset()
        pullRequests.reset()
        comments.reset()
        registerAgent.execute(testAgent())
        project = testProjects.create(viewer)
    }

    @Test
    @DisplayName("PR을 병합하면 이슈가 닫히게 하고, PR의 주소를 이슈에 알린다. 이슈의 한 범위만 맡았거나 라벨로 시작하지 않은 작업이면 닫지 않는다")
    fun closesIssue() {
        assign(1, submit(1))
        assign(2, submit(2, scope = "auth"))
        submit(3)
        repeat(3) { runNextTask.execute() }
        sendReplies.execute()

        assertEquals(listOf("Closes #1", null, null), pullRequests.bodies.map { body -> body.lines().find { it.startsWith("Closes") } })
        assertEquals(listOf("PR을 생성했습니다. ${FakePullRequests.PR_URL}", "PR을 생성했습니다. ${FakePullRequests.PR_URL}"), written())
    }

    @Test
    @DisplayName("승인한 뒤에 이슈의 제목을 바꿔도 commit과 PR의 제목은 승인한 제목이다")
    fun usesApprovedTitle() {
        assign(1, submit(1), ApprovedText("승인한 제목", "승인한 본문"))
        issueTitles.remember(project.ref, mapOf(1 to "바꿔치기한 제목", 2 to "지금 제목"))
        assign(2, submit(2))
        repeat(2) { runNextTask.execute() }

        assertTrue(pullRequests.titles[0].startsWith("승인한 제목") && workspaceManager.messages[0].startsWith("승인한 제목"), "${pullRequests.titles} ${workspaceManager.messages}")
        assertTrue(pullRequests.titles[1].startsWith("지금 제목"), "${pullRequests.titles}")
    }

    @Test
    @DisplayName("기본 브랜치가 아닌 곳에 병합하면 GitHub가 이슈를 닫지 않으므로 닫힌다고 적지 않는다")
    fun tellsIssueStaysOpen() {
        jdbcClient.sql("update github_repository set default_branch = 'develop' where id = ?").param(project.repository.id).update()
        assign(1, submit(1))
        runNextTask.execute()
        assertTrue("이 PR을 병합해도 이슈는 자동으로 닫히지 않습니다." in pullRequests.bodies.single() && "Closes" !in pullRequests.bodies.single())
    }

    @Test
    @DisplayName("작업이 실패하거나 취소되면 라벨로 다시 맡기는 방법을 이슈에 알리고, 에이전트가 물으면 질문을 이슈에 단다")
    fun reportsOutcome() {
        agentRunner.behavior = { AgentResult(AgentOutcome.FAILED, finalResponse = null, sessionId = "s", cliVersion = "1", failureReason = "멈췄다") }
        assign(1, submit(1))
        runNextTask.execute()
        val canceled: TaskId = submit(2).also { assign(2, it) }
        cancelTask.execute(canceled, viewer)
        agentRunner.behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "확인했다.\n\n${AgentQuestion.EXAMPLE}", sessionId = "s", cliVersion = "1") }
        assign(3, submit(3))
        runNextTask.execute()
        sendReplies.execute()

        val (failure: String, cancellation: String, question: String) = written()
        assertTrue(failure.startsWith("작업을 완료하지 못했습니다.") && AGAIN in failure && "/ade" !in failure, failure)
        assertTrue(cancellation.startsWith("작업을 취소했습니다.") && AGAIN in cancellation && "/ade" !in cancellation, cancellation)
        assertTrue("답변이 필요합니다." in question, question)
        assertEquals("ASKED", jdbcClient.sql("select status from task where issue_number = 3").query(String::class.java).single())
    }

    // 서버가 단 댓글. 맨 앞에 붙이는 표시(Reply)는 뺀다.
    private fun written(): List<String> = comments.written.map { it.substringAfter("-->\n") }

    private fun submit(issue: Int, scope: String? = null): TaskId = taskSubmitter.submit(TaskOrder(projectCatalog.getReady(project.ref), issue, scope, null, "kotlin-backend", emptyList())).task.id

    private fun assign(issue: Int, task: TaskId, approved: ApprovedText? = null) =
        issueAssignmentRepository.append(IssueAssignment(AssignmentId.next(), project.ref, issue, Instant.now(), "octo", grade = null, approved, task, refusal = null, createdAt = Instant.now()))

    companion object {
        private const val AGAIN = "이슈에 `ade` 라벨을 다시 붙여 주세요."
    }
}
