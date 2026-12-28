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
import java.time.Clock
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
    private val collectIssueTitles = CollectIssueTitles(IssueTitleCollector(projectCatalog, issueTitleRepository, issueTitles, gitHub, Clock.systemUTC()))

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("issue_title", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task", "analysis").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("delete from agent where name = 'title-analyst'").update()
    }

    @Test
    @DisplayName("작업이나 분석이 있는 이슈의 제목만 한 번 읽는다. 없는 이슈는 한 시간 뒤에 다시 찾고, GitHub에 닿지 않으면 다음에 다시 한다")
    fun readsOnce() {
        listOf(1, 2).forEach { insert(it) }
        listOf(2, 3).forEach { insertAnalysis(it) }
        gitHub.issues["octo/sample"] = listOf(testIssue(1, "보이지\uDB40\uDC41 않는 글자 "), testIssue(2, "😀".repeat(400)), testIssue(9, "맡기지 않은 이슈"))
        gitHub.failure = GitHubUnavailableException("끊김")
        collectIssueTitles.execute()
        assertEquals(emptyList<String>(), titles())
        gitHub.failure = null

        collectIssueTitles.execute()

        assertEquals(listOf("1 보이지 않는 글자", "2 ${"😀".repeat(300)}", "3 null"), titles())
        gitHub.asked.clear()
        collectIssueTitles.execute()
        assertEquals(emptyList<Int>(), gitHub.asked)

        jdbcClient.sql("update issue_title set read_at = read_at - interval 61 minute").update()
        gitHub.issues["octo/sample"] = listOf(testIssue(3, "이름이 바뀐 저장소의 이슈"))
        collectIssueTitles.execute()
        assertEquals(listOf(3), gitHub.asked)
        assertEquals("3 이름이 바뀐 저장소의 이슈", titles().last())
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

    private fun insertAnalysis(issue: Int) {
        jdbcClient.sql("insert ignore into agent (name, created_at) values ('title-analyst', now(6))").update()
        jdbcClient.sql("insert into analysis (id, repo, issue_number, agent_name, status, created_at) values (?, 'octo/sample', ?, 'title-analyst', 'QUEUED', now(6))").params("ana_$issue", issue).update()
    }

    private fun titles(): List<String> = jdbcClient.sql("select concat(issue_number, ' ', ifnull(title, 'null')) from issue_title order by issue_number").query(String::class.java).list().filterNotNull()
}
