package com.ade.application

import com.ade.FakeAgentRunner
import com.ade.FakePullRequestComments
import com.ade.FakeWorkerConfiguration
import com.ade.FakeWorkspaceManager
import com.ade.MySqlTestConfiguration
import com.ade.domain.IssueAuthor
import com.ade.domain.PostedComment
import com.ade.domain.Remark
import com.ade.domain.TaskFilter
import com.ade.domain.TaskId
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.util.unit.DataSize

// 디스크가 차기 전에 새 작업을 멈추는 흐름. 남은 자리는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class DiskShortageTest(
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val sendReplies: SendReplies,
    @param:Autowired private val runNextTask: RunNextTask,
    @param:Autowired private val runNextAnalysis: RunNextAnalysis,
    @param:Autowired private val getTask: GetTask,
    @param:Autowired private val getTaskBoard: GetTaskBoard,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val agentRunner: FakeAgentRunner,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val workspaceManager: FakeWorkspaceManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @AfterEach
    fun clean() {
        workspaceManager.reset()
        listOf("task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "issue_watch", "reply", "pull_request", "task_prior", "task", "analysis")
            .forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("디스크가 모자라면 맡기만 하고 시작하지 않으며, 이유를 이슈의 답과 화면에 알린다. 자리가 나면 저절로 시작한다")
    fun waitsForDisk() {
        clean()
        agentRunner.reset()
        comments.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
        jdbcClient.sql("insert into issue_watch (repo, started_at, read_until) values ('octo/sample', '2026-01-01', '2026-01-01')").update()
        jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at) values ('ana_1', 'octo/sample', 9, 'kotlin-backend', 'QUEUED', utc_timestamp(6))").update()
        workspaceManager.freeSpace = DataSize.ofMegabytes(5 * 1024 - 1)
        val now: Instant = Instant.now()
        comments.posted += PostedComment(1, isPullRequest = false, Remark("https://github.com/octo/sample/issues/1#1", IssueAuthor("octo", "OWNER"), "/ade", now), now)

        submitIssueRequests.execute()
        sendReplies.execute()
        assertTrue("디스크가 모자라" in comments.written.single(), "${comments.written}")
        assertFalse(runNextTask.execute())
        assertEquals(0, runNextAnalysis.execute())
        val id = TaskId(checkNotNull(jdbcClient.sql("select id from task").query(String::class.java).single()))
        assertEquals(5 * 1024L - 1, getTask.execute(id).wait?.disk?.free?.toMegabytes())
        assertNotNull(getTaskBoard.execute(viewer = null, TaskFilter(repo = null, stage = null, page = 0)).diskShortage)

        workspaceManager.freeSpace = DataSize.ofGigabytes(5)
        assertNull(getTask.execute(id).wait)
        assertTrue(runNextTask.execute())
        assertEquals(listOf(id.value), agentRunner.ran)
    }
}
