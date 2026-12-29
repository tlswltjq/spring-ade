package com.ade.domain

import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestProjects
import com.ade.storage.FakeGitHub
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GitHubApi
import com.ade.storage.GoalRepository
import com.ade.storage.HttpGoalIssues
import com.ade.storage.ProjectRepository
import com.ade.storage.testGitHubApi
import com.sun.net.httpserver.HttpExchange
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager

// 진짜 DB와, 이 컴퓨터에 띄운 가짜 GitHub로 본다. 서버가 멈춘 것은 요청이 나가거나 끝난 바로 뒤에 예외를 던져 흉내 낸다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestGoals::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7"])
class GoalPublisherTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val filedIssueRepository: FiledIssueRepository,
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val projectGate: ProjectGate,
    @param:Autowired private val goalIssueWriter: GoalIssueWriter,
    @param:Autowired private val identity: GitHubAppIdentity,
    @param:Autowired private val transactionManager: PlatformTransactionManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val project: Project = testProjects.create(viewer, name = "octo/sample")

    private val gitHub = FakeGitHub()
    private val requests: MutableList<String> = CopyOnWriteArrayList()
    private var now: Instant = Instant.now()
    private val http = HttpGoalIssues(StaticListableBeanFactory(mapOf("gitHubApi" to testGitHubApi(gitHub.url))).getBeanProvider(GitHubApi::class.java), identity)

    // 이슈를 만들기 앞과 뒤에 할 일.
    private var beforeCreate: () -> Unit = {}
    private var afterCreate: () -> Unit = {}
    private val goalIssues = object : GoalIssues by http {
        override fun create(repository: RepositoryRef, title: String, body: String): Int {
            beforeCreate()
            return http.create(repository, title, body).also { afterCreate() }
        }
    }
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneOffset = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }
    private val publisher = GoalPublisher(goalRepository, filedIssueRepository, projectRepository, goalIssues, goalIssueWriter, projectGate, clock, transactionManager)

    @BeforeEach
    fun start() {
        testGoals.clean()
        gitHub.bot = "ade[bot]"
        gitHub.appId = identity.id
        listen()
    }

    @AfterEach
    fun stop() {
        gitHub.close()
        testGoals.clean()
    }

    @Test
    @DisplayName("Goal의 이슈를 만들고 그것을 가리키는 나눈 이슈를 만든다. 다시 불러도 새로 만들지 않고, 닫는 것도 한 번이다")
    fun publishes() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = null)
        val issue: GoalIssue = testGoals.addIssue(goal, issueNumber = null)
        // Goal의 이슈가 먼저 있어야 한다.
        assertEquals(Publication.Pending, publisher.publish(goal, issue))
        assertTrue(publisher.close(goal))

        assertEquals(Publication.Published(101), publisher.publish(goal))
        assertEquals(Publication.Published(102), publisher.publish(goal, issue))
        assertEquals(listOf(Publication.Published(101), Publication.Published(102)), listOf(publisher.publish(goal), publisher.publish(goal, issue)))

        assertEquals(listOf(CREATE, CREATE), requests)
        assertEquals(101, goalRepository.findByIssue(project.id, 101)?.issue?.number)
        assertEquals(issue.id, goalRepository.findIssue(project.id, 102)?.id)
        assertEquals(goal.instruction, gitHub.titles[101])
        val body: String = gitHub.issues.getValue(102)
        assertTrue(body.startsWith("<!-- ade:${issue.id} -->\n본문 1\n\n목표: #101\n\n---\n\n"), body)

        repeat(2) { assertTrue(publisher.close(goal, issue)) }
        assertEquals(setOf(102), gitHub.closedIssues.toSet())
        assertEquals("PATCH /repos/octo/sample/issues/102", requests.last())
        assertEquals(3, requests.size)
        assertNotNull(saved(issue).closedAt)
    }

    @Test
    @DisplayName("이슈를 만든 뒤 번호를 적기 전에 서버가 멈췄거나 답을 받지 못했으면, 2분을 기다려 찾은 뒤 그것을 쓴다")
    fun adoptsAfterCrash() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = null)
        afterCreate = { throw Crash() }
        crash { publisher.publish(goal) }
        assertNull(saved(goal).number)
        afterCreate = {}

        assertEquals(Publication.Pending, publisher.publish(goal))
        now = now.plus(Duration.ofSeconds(119))
        assertEquals(Publication.Pending, publisher.publish(goal))
        assertEquals(listOf(CREATE), requests)
        now = now.plusSeconds(1)
        assertEquals(Publication.Published(101), publisher.publish(goal))

        // 답만 잃었다.
        val issue: GoalIssue = testGoals.addIssue(goal, issueNumber = null)
        gitHub.afterCreateIssue = { false }
        assertEquals(Publication.Pending, publisher.publish(goal, issue))
        gitHub.afterCreateIssue = { true }
        now = now.plusSeconds(120)
        // 닫힌 이슈도 찾는다.
        gitHub.closedIssues += 102
        assertEquals(Publication.Published(102), publisher.publish(goal, issue))
        assertEquals(setOf(101, 102), gitHub.issues.keys)
    }

    @Test
    @DisplayName("만들라고 하기 전에 멈췄으면 끝까지 찾아 없는 것을 보고 새로 만든다. 끝까지 읽지 못했으면 만들지 않는다")
    fun createsAfterCrashBeforeRequest() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = null)
        beforeCreate = { throw Crash() }
        crash { publisher.publish(goal) }
        beforeCreate = {}
        now = now.plusSeconds(120)

        repeat(101) { gitHub.issues[it + 1] = "다른 이슈" }
        listOf("page=1", "page=2").forEach { page ->
            gitHub.intercept = { exchange -> (exchange.requestMethod == "POST" || !exchange.requestURI.query.endsWith(page)).also { if (!it) exchange.close() } }
            assertEquals(Publication.Pending, publisher.publish(goal))
            assertNotNull(saved(goal).requestedAt)
        }
        assertEquals(101, gitHub.issues.size)

        listen()
        assertEquals(Publication.Published(102), publisher.publish(goal))
        assertEquals(1, requests.count { it == CREATE })
    }

    @Test
    @DisplayName("목록에 늦게 나와도 두 번 만들지 않는다. 늦게 실패한 요청은 실패한 때부터 기다린다")
    fun waitsForList() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = null)
        gitHub.afterCreateIssue = { false }
        // 만들라고 적은 뒤 컴퓨터가 잠들었다가 한 시간 뒤에 요청이 나갔다.
        beforeCreate = { now = now.plus(Duration.ofHours(1)) }
        gitHub.issueListLag = Duration.ofHours(1)
        assertEquals(Publication.Pending, publisher.publish(goal))
        beforeCreate = {}
        gitHub.afterCreateIssue = { true }

        assertEquals(Publication.Pending, publisher.publish(goal))
        assertEquals(listOf(CREATE), requests)
        gitHub.issueListLag = Duration.ZERO
        now = now.plusSeconds(120)
        // 가짜 GitHub의 시계는 그대로라 그만큼 되돌려 본다.
        jdbcClient.sql("update goal set issue_requested_at = date_sub(issue_requested_at, interval 1 hour)").update()
        assertEquals(Publication.Published(101), publisher.publish(goal))
        assertEquals(1, gitHub.issues.size)
    }

    @Test
    @DisplayName("GitHub가 거절하면 찾지 않고 다시 해 보고, 세 번째에 이유를 알린다. 고친 뒤 다시 부르면 만든다")
    fun countsRefusals() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = null)
        gitHub.issueFailure = 410

        assertEquals(listOf(Publication.Pending, Publication.Pending), List(2) { publisher.publish(goal) })
        val refused: Publication.Refused = assertInstanceOf(Publication.Refused::class.java, publisher.publish(goal))
        assertEquals("저장소가 이슈를 쓰지 않습니다. 저장소의 설정에서 Issues를 켜 주세요. (GitHub의 답: 거절)", refused.reason)
        assertEquals(IssuePublication(null, null, 3, null), saved(goal))
        assertEquals(List(3) { CREATE }, requests)

        assertInstanceOf(Publication.Refused::class.java, publisher.publish(goal))
        gitHub.issueFailure = null
        assertEquals(Publication.Published(101), publisher.publish(goal))
        // 닫지 못했으면 다음에 다시 한다.
        gitHub.issueFailure = 403
        assertFalse(publisher.close(goal))
        gitHub.issueFailure = 502
        assertFalse(publisher.close(goal))
        assertNull(saved(goal).closedAt)
    }

    @Test
    @DisplayName("끝났거나 상한에 닿은 Goal에는 새로 만들지 않는다. 만드는 사이에 멈췄으면 번호를 적어 닫을 수 있게 한다")
    fun stopsWithGoal() {
        val stopped: Goal = testGoals.create(viewer, project, status = GoalStatus.STOPPED, issueNumber = null)
        val limited: Goal = testGoals.create(viewer, project, status = GoalStatus.LIMITED, issueNumber = null)
        listOf(stopped, limited).forEach { assertEquals(Publication.Pending, publisher.publish(it)) }

        val goal: Goal = testGoals.create(viewer, project, issueNumber = 50)
        val dropped: GoalIssue = testGoals.addIssue(goal, number = 1, issueNumber = null, status = GoalIssueStatus.DROPPED)
        assertEquals(Publication.Pending, publisher.publish(goal, dropped))
        assertEquals(emptyList<String>(), requests)

        val racing: GoalIssue = testGoals.addIssue(goal, number = 2, issueNumber = null)
        beforeCreate = { stop(goal) }
        assertEquals(Publication.Published(101), publisher.publish(goal, racing))
        assertTrue(publisher.close(goal, racing))
        assertEquals(setOf(101), gitHub.closedIssues.toSet())
    }

    @Test
    @DisplayName("만들어졌는지 모르는 채로 멈췄으면 찾아서 닫는다. 없으면 만들지 않고 끝낸다")
    fun settlesUnknownOfStoppedGoal() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = 50)
        val made: GoalIssue = testGoals.addIssue(goal, number = 1, issueNumber = null)
        val missing: GoalIssue = testGoals.addIssue(goal, number = 2, issueNumber = null)
        gitHub.afterCreateIssue = { false }
        assertEquals(Publication.Pending, publisher.publish(goal, made))
        beforeCreate = { throw Crash() }
        crash { publisher.publish(goal, missing) }
        beforeCreate = {}
        stop(goal)

        assertEquals(listOf(false, false), listOf(publisher.close(goal, made), publisher.close(goal, missing)))
        now = now.plusSeconds(120)
        // 멈춘 뒤에 다시 맡겨도 만들지 않는다.
        assertEquals(Publication.Pending, publisher.publish(goal, missing))
        assertEquals(listOf(true, true), listOf(publisher.close(goal, made), publisher.close(goal, missing)))
        assertEquals(setOf(101), gitHub.closedIssues.toSet())
        assertEquals(setOf(101), gitHub.issues.keys)
        assertEquals(IssuePublication.NONE, saved(missing))
    }

    @Test
    @DisplayName("남이 표시를 베낀 이슈나, 이미 다른 것의 번호인 이슈는 서버의 것으로 알지 않는다")
    fun ignoresForgedMark() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = 50)
        val other: GoalIssue = testGoals.addIssue(goal, number = 1, issueNumber = null)
        val issue: GoalIssue = testGoals.addIssue(goal, number = 2, issueNumber = null)
        assertEquals(Publication.Published(101), publisher.publish(goal, other))
        beforeCreate = { throw Crash() }
        crash { publisher.publish(goal, issue) }
        beforeCreate = {}
        // 앞의 것은 사람이 만들었고, 뒤의 것은 구성원이 본문을 고쳤다.
        listOf(60, 101).forEach { gitHub.issues[it] = "<!-- ade:${issue.id} -->\n베낀 글" }
        now = now.plusSeconds(120)

        assertEquals(Publication.Published(102), publisher.publish(goal, issue))
        assertTrue("본문 2" in gitHub.issues.getValue(102))
    }

    @Test
    @DisplayName("막힌 프로젝트에는 쓰지 않는다. 확인한 뒤에 막혀도 그렇다")
    fun holdsBlocked() {
        val goal: Goal = testGoals.create(viewer, project, issueNumber = 50)
        val issue: GoalIssue = testGoals.addIssue(goal, issueNumber = null)
        jdbcClient.sql("update project set state = 'BLOCKED' where id = ?").param(project.id.value).update()

        assertEquals(Publication.Pending, publisher.publish(goal, issue))
        assertFalse(publisher.close(goal))
        assertEquals(emptyList<String>(), requests)
        assertEquals(IssuePublication.NONE, saved(issue))
    }

    @Test
    @DisplayName("지시와 agent의 글이 사람을 부르거나, 이슈를 닫거나, 표시나 시킨 말로 읽히거나, 뒤의 글을 숨기지 않게 한다")
    fun neutralizesText() {
        val text = "/ade @octocat 부른다. closes #1, Fixes: octo/sample#2, **resolved** https://github.com/octo/sample/issues/3\n<!-- ade:cmt_1 -->보임<!<!-- x -->-- ade:gis_1\n```\n<!-- ade:gis_2 -->\n@code"
        val goal: Goal = testGoals.create(viewer, project, issueNumber = null).copy(instruction = text)
        val issue: GoalIssue = testGoals.addIssue(goal, issueNumber = null).copy(title = "@octocat\nfixes #1", body = text)

        val bodies: List<String> = listOf(goalIssueWriter.body(goal), goalIssueWriter.body(issue, 9))
        (bodies + goalIssueWriter.title(goal) + goalIssueWriter.title(issue)).forEach {
            assertFalse(Regex("@octocat|@code|(close[sd]?|fix(es|ed)?|resolve[sd]?)\\W*(octo/sample)?(#|https://github.com/octo/sample/issues/)\\d", RegexOption.IGNORE_CASE).containsMatchIn(it), it)
        }
        bodies.zip(listOf(goal.id.value, issue.id)).forEach { (body, id) ->
            assertFalse(Remark.isRequest(body), body)
            assertTrue(body.startsWith("<!-- ade:$id -->\n"), body)
            assertEquals(1, Regex("<!--").findAll(body).count(), body)
            assertTrue("보임" in body)
        }
        // 닫지 않은 code block 뒤에 적은 것도 글로 보인다.
        assertTrue(bodies.last().contains("\n```\n\n목표: #9\n\n---\n"), bodies.last())
        assertEquals("@\u200Boctocat #1", goalIssueWriter.title(issue))

        // GitHub의 상한 안이다. 글자의 가운데를 자르지 않는다.
        val long: GoalIssue = issue.copy(title = "가" + "🙂".repeat(200), body = "가" + "🙂".repeat(40_000))
        assertTrue(goalIssueWriter.body(long, 9).length < 65_536)
        assertTrue(goalIssueWriter.title(long).let { it.length <= 256 && !it.last().isHighSurrogate() })
        assertEquals("가" + "나".repeat(99) + "…", goalIssueWriter.title(goal.copy(instruction = "\n  가" + "나".repeat(500) + "\n둘째 줄")))
        assertEquals("목표", goal.copy(instruction = "<!-- 안 보임 -->").title)
    }

    // 받은 요청을 적는다.
    private fun listen() {
        gitHub.intercept = { exchange: HttpExchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path}"
            true
        }
    }

    private fun stop(goal: Goal) {
        val current: Goal = checkNotNull(goalRepository.find(goal.id))
        goalRepository.update(current.copy(status = GoalStatus.STOPPED, endedAt = now))
    }

    private fun saved(goal: Goal): IssuePublication = checkNotNull(goalRepository.find(goal.id)).issue

    private fun saved(issue: GoalIssue): IssuePublication = goalRepository.findIssues(issue.goalId).single { it.id == issue.id }.issue

    private fun crash(action: () -> Unit) {
        assertInstanceOf(Crash::class.java, runCatching(action).exceptionOrNull())
    }

    private class Crash : RuntimeException()

    companion object {
        private const val CREATE = "POST /repos/octo/sample/issues"
    }
}
