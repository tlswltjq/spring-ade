package com.ade.application

import com.ade.FakeIssueList
import com.ade.FakeWorkerConfiguration
import com.ade.MySqlTestConfiguration
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.IssueTitleCollector
import com.ade.domain.IssueTitles
import com.ade.domain.ProjectCatalog
import com.ade.storage.IssueTitleRepository
import com.ade.testIssue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient

// 댓글이나 API로 맡긴 작업의 이슈 제목을 채우는 흐름. GitHub는 가짜다.
@Tag("db")
@Import(MySqlTestConfiguration::class, FakeWorkerConfiguration::class)
@SpringBootTest(properties = ["ade.worker.enabled=true", "ade.worker.initial-delay=1h"])
class CollectIssueTitlesTest(
    @param:Autowired private val projectCatalog: ProjectCatalog,
    @param:Autowired private val issueTitleRepository: IssueTitleRepository,
    @param:Autowired private val issueTitles: IssueTitles,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val gitHub = FakeIssueList()
    private val collectIssueTitles = CollectIssueTitles(IssueTitleCollector(projectCatalog, issueTitleRepository, issueTitles, gitHub))

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("issue_title", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("작업이 있는 이슈의 제목만 한 번 읽는다. 없는 이슈는 다시 묻지 않고, GitHub에 닿지 않으면 다음에 다시 한다")
    fun readsOnce() {
        listOf(1, 2, 3).forEach { insert(it) }
        gitHub.issues["octo/sample"] = listOf(testIssue(1, "보이지\uDB40\uDC41 않는 글자 "), testIssue(2, "😀".repeat(400)), testIssue(9, "맡기지 않은 이슈"))
        gitHub.failure = GitHubUnavailableException("끊김")
        collectIssueTitles.execute()
        assertEquals(emptyList<String>(), titles())
        gitHub.failure = null

        collectIssueTitles.execute()

        assertEquals(listOf("1 보이지 않는 글자", "2 ${"😀".repeat(300)}", "3 null"), titles())
        // 다시 읽으면 실패하게 해도 읽을 것이 없다.
        jdbcClient.sql("update issue_title set title = '적어 둔 것' where issue_number = 1").update()
        collectIssueTitles.execute()
        assertEquals("1 적어 둔 것", titles().first())
    }

    @Test
    @DisplayName("한 번에 20개까지만 새 이슈부터 읽고, 다음에 이어서 읽는다")
    fun readsLittleByLittle() {
        (1..25).forEach { insert(it) }
        gitHub.issues["octo/sample"] = (1..25).map { testIssue(it) }

        collectIssueTitles.execute()
        assertEquals((6..25).map { "$it 이슈 $it" }, titles())
        collectIssueTitles.execute()
        assertEquals(25, titles().size)
    }

    private fun insert(issue: Int) {
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'main', 'QUEUED', now(6), now(6))").params("tsk_$issue", issue).update()
    }

    private fun titles(): List<String> = jdbcClient.sql("select concat(issue_number, ' ', ifnull(title, 'null')) from issue_title order by issue_number").query(String::class.java).list().filterNotNull()
}
