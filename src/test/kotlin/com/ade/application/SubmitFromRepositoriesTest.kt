package com.ade.application

import com.ade.FakePullRequestComments
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.IssueAuthor
import com.ade.domain.PostedComment
import com.ade.domain.Remark
import com.ade.domain.RepositoryRef
import com.ade.testAgent
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 저장소가 여럿일 때 이슈의 댓글로 맡기는 흐름.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(
    properties = [
        "ade.worker.enabled=true", "ade.worker.initial-delay=1h",
        "ade.repositories[0].name=octo/first", "ade.repositories[0].base-branch=main",
        "ade.repositories[1].name=octo/second", "ade.repositories[1].base-branch=main",
    ],
)
class SubmitFromRepositoriesTest(
    @param:Autowired private val submitIssueRequests: SubmitIssueRequests,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val comments: FakePullRequestComments,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    @Test
    @DisplayName("저장소 하나의 댓글을 읽지 못해도 다른 저장소의 일은 접수하고, 읽게 되면 그 저장소의 일도 접수한다")
    fun continuesWithOthers() {
        listOf("issue_request", "issue_watch", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        comments.reset()
        registerAgent.execute(testAgent(resource = "claude-main"))
        submitIssueRequests.execute()
        // 앞의 저장소를 읽지 못한다.
        comments.broken += "octo/first"
        post(issue = 1)

        submitIssueRequests.execute()
        assertEquals(listOf("octo/second"), repositories())

        comments.broken.clear()
        post(issue = 2)
        submitIssueRequests.execute()
        assertEquals(listOf("octo/first", "octo/second"), repositories())
    }

    // 가짜 GitHub는 모든 저장소에 같은 댓글을 준다. 댓글 하나는 먼저 읽은 저장소가 한 번만 접수한다.
    private fun post(issue: Int) {
        val writtenAt: Instant = comments.currentTime(RepositoryRef("octo/second")).plusSeconds(60)
        comments.posted += PostedComment(issue, isPullRequest = false, Remark("url-$issue", IssueAuthor("octo", "OWNER"), "/ade 고친다", writtenAt), writtenAt)
    }

    private fun repositories(): List<String> = jdbcClient.sql("select repo from task order by repo").query(String::class.java).list().filterNotNull()
}
