package com.ade.domain

import com.ade.MySqlTestConfiguration
import com.ade.TestGoals
import com.ade.TestProjects
import com.ade.storage.FakeGitHub
import com.ade.storage.FiledIssueRepository
import com.ade.storage.GitHubApi
import com.ade.storage.GoalRepository
import com.ade.storage.HttpGoalIssues
import com.ade.storage.HttpIssueList
import com.ade.storage.ProjectRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.testGitHubApi
import com.sun.net.httpserver.HttpExchange
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager

// 진짜 DB와, 이 컴퓨터에 띄운 가짜 GitHub로 본다. 서버가 멈춘 것은 요청이 나가거나 끝난 바로 뒤에 예외를 던져 흉내 낸다(GoalPublisherTest와 같다).
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestGoals::class)
@SpringBootTest(properties = ["ade.mode=app", "ade.app.operator-id=7"])
class IssueFilerTest(
    @param:Autowired private val testProjects: TestProjects,
    @param:Autowired private val testGoals: TestGoals,
    @param:Autowired private val filedIssueRepository: FiledIssueRepository,
    @param:Autowired private val projectRepository: ProjectRepository,
    @param:Autowired private val goalRepository: GoalRepository,
    @param:Autowired private val pullRequestRepository: PullRequestRepository,
    @param:Autowired private val filedIssueWriter: FiledIssueWriter,
    @param:Autowired private val filedIssues: FiledIssues,
    @param:Autowired private val projectGate: ProjectGate,
    @param:Autowired private val identity: GitHubAppIdentity,
    @param:Autowired private val transactionManager: PlatformTransactionManager,
    @param:Autowired private val jdbcClient: JdbcClient,
) {
    private val viewer: Viewer = testProjects.viewer()
    private val project: Project = testProjects.create(viewer, name = "octo/sample")

    private val gitHub = FakeGitHub()
    private val requests: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    private var now: Instant = Instant.now()
    private val api: ObjectProvider<GitHubApi> = StaticListableBeanFactory(mapOf("gitHubApi" to testGitHubApi(gitHub.url))).getBeanProvider(GitHubApi::class.java)
    private val http = HttpGoalIssues(api, identity)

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
    private val filer = IssueFiler(
        filedIssueRepository, projectRepository, goalRepository, pullRequestRepository, HttpIssueList(api, goalRepository, filedIssueRepository), goalIssues, filedIssueWriter, projectGate, clock, transactionManager,
    )

    @BeforeEach
    fun start() {
        clean()
        gitHub.bot = "ade[bot]"
        gitHub.appId = identity.id
        listen()
    }

    @AfterEach
    fun stop() {
        gitHub.close()
        clean()
    }

    private fun clean() {
        testGoals.clean()
        jdbcClient.sql("delete from filed_issue").update()
    }

    @Test
    @DisplayName("적어 둔 이슈를 한 번만 만든다. 번호로 어디에서 등록했고 몇 단계째인지 알 수 있다")
    fun files() {
        val screen: FiledIssue = append("화면에서 적었다", screen = true)
        val work: FiledIssue = append("작업에서 발견했다", depth = 2)
        assertNull(filedIssues.find(project.ref, 101))

        repeat(2) { filer.fileAll() }

        assertEquals(listOf("FILED 101 null", "FILED 102 null"), listOf(screen, work).map { describe(it) })
        assertEquals(listOf(CREATE, CREATE), requests.filter { it.startsWith("POST") })
        assertEquals("작업에서 발견했다", gitHub.titles[102])
        val body: String = gitHub.issues.getValue(102)
        assertTrue(body.startsWith("<!-- ade:${work.id} -->\n본문\n\n## 근거\n\n- src/A.kt:3 여기\n\n---\n\nADE가 #7 작업 중에 발견해"), body)
        assertEquals(listOf("SCREEN 0 true", "WORK 2 false"), listOf(101, 102).map { number -> filedIssues.find(project.ref, number)!!.let { "${it.origin} ${it.depth} ${it.mayStartAlone}" } })
        assertNull(filedIssues.find(project.ref, 103))
        assertNull(filedIssues.find(RepositoryRef("octo/sample"), 101))
        assertNotNull(saved(work).settledAt)
    }

    @Test
    @DisplayName("이슈를 만든 뒤 번호를 적기 전에 서버가 멈췄거나 답을 받지 못했으면, 5분을 기다려 찾은 뒤 그것을 쓴다")
    fun adoptsAfterCrash() {
        val issue: FiledIssue = append("하나")
        afterCreate = { throw Crash() }
        assertInstanceOf(Crash::class.java, runCatching { filer.file(issue) }.exceptionOrNull())
        afterCreate = {}
        assertNull(saved(issue).issue.number)

        filer.fileAll()
        now = now.plusSeconds(299)
        filer.fileAll()
        assertEquals("PENDING null null", describe(issue))
        now = now.plusSeconds(1)
        // 그사이 사람이 제목을 바꾸고 닫았어도 찾는다.
        gitHub.titles[101] = "바꾼 제목"
        gitHub.closedIssues += 101
        filer.fileAll()
        assertEquals("FILED 101 null", describe(issue))

        // 답만 잃었다.
        val second: FiledIssue = append("둘")
        gitHub.afterCreateIssue = { false }
        assertEquals(FiledIssueStatus.PENDING, filer.file(second).status)
        gitHub.afterCreateIssue = { true }
        now = now.plusSeconds(300)
        filer.fileAll()
        assertEquals("FILED 102 null", describe(second))
        assertEquals(setOf(101, 102), gitHub.issues.keys)
    }

    @Test
    @DisplayName("만들라고 하기 전에 멈췄으면 찾아 없는 것을 보고 새로 만든다. 찾지 못했으면 만들지 않는다")
    fun createsAfterCrashBeforeRequest() {
        val issue: FiledIssue = append("하나")
        beforeCreate = { throw Crash() }
        assertInstanceOf(Crash::class.java, runCatching { filer.file(issue) }.exceptionOrNull())
        beforeCreate = {}
        now = now.plusSeconds(300)
        gitHub.intercept = { exchange -> false.also { exchange.close() } }
        filer.fileAll()
        assertEquals("PENDING null null", describe(issue))
        assertNotNull(saved(issue).issue.requestedAt)

        listen()
        filer.fileAll()
        assertEquals("FILED 101 null", describe(issue))
        assertEquals(1, gitHub.issues.size)
    }

    @Test
    @DisplayName("남이 표시를 베낀 이슈나 이미 다른 것의 번호인 이슈는 서버의 것으로 알지 않는다")
    fun ignoresForgedMark() {
        val other: FiledIssue = append("다른 것")
        filer.file(other)
        val issue: FiledIssue = append("하나")
        beforeCreate = { throw Crash() }
        runCatching { filer.file(issue) }
        beforeCreate = {}
        listOf(60, 101).forEach { gitHub.issues[it] = "<!-- ade:${issue.id} -->\n베낀 글" }
        now = now.plusSeconds(300)
        filer.fileAll()
        assertEquals("FILED 102 null", describe(issue))
    }

    @Test
    @DisplayName("제목이 같은 열린 이슈가 있으면 만들지 않는다. 사람이 쓴 이슈와 방금 만들어 목록에 없는 이슈도 본다. 제목이 다르면 만든다")
    fun findsDuplicates() {
        repeat(101) { gitHub.issues[it + 1] = "본문" }
        gitHub.titles[1] = "주문 API가 `500`을 돌려준다."
        gitHub.issueListLag = Duration.ofHours(1)
        val same: FiledIssue = append("주문 api가 500을 돌려준다")
        val first: FiledIssue = append("결제 API가 500을 돌려준다")
        val second: FiledIssue = append("결제 API가 500을 돌려준다!", taskId = "tsk_2")
        filer.fileAll()
        assertEquals(listOf("DUPLICATE null 1", "FILED 102 null", "DUPLICATE null 102"), listOf(same, first, second).map { describe(it) })
        assertEquals(1, filer.file(append("결제 API가 500을 돌려준다", screen = true)).let { if (it.duplicateOf == 102) 1 else 0 })
        assertEquals(1, requests.count { it == CREATE })
        assertEquals(102, saved(second).number)
        // 같은 이슈가 있어 등록하지 않은 것은 그 번호의 출처가 아니다.
        assertNull(filedIssues.find(project.ref, 1))
        assertEquals(first.id, filedIssues.find(project.ref, 102)?.id)
    }

    @Test
    @DisplayName("GitHub에 올리며 다듬은 제목과도 견준다. 등록한 기록을 잃었어도 열린 이슈를 또 만들지 않는다")
    fun comparesPublishedTitle() {
        filer.file(append("Fix #12 회귀가 생겼다"))
        assertEquals("#12 회귀가 생겼다", gitHub.titles[101])
        jdbcClient.sql("delete from filed_issue").update()
        assertEquals("DUPLICATE null 101", describe(filer.file(append("Fix #12 회귀가 생겼다"))))
    }

    @Test
    @DisplayName("사람이 하지 않기로 하고 닫은 것은 에이전트가 또 발견해도 등록하지 않는다. 끝내고 닫은 것과 사람이 다시 적은 것은 등록한다")
    fun respectsDecline() {
        filer.file(append("하나"))
        gitHub.closedIssues += 101
        gitHub.notPlannedIssues += 101
        assertEquals("DUPLICATE null 101", describe(filer.file(append("하나", taskId = "tsk_2"))))
        assertEquals("FILED 102 null", describe(filer.file(append("하나", screen = true))))

        gitHub.closedIssues += 102
        gitHub.notPlannedIssues.clear()
        assertEquals("FILED 103 null", describe(filer.file(append("하나", taskId = "tsk_3"))))
    }

    @Test
    @DisplayName("같은 제목을 함께 등록해도 이슈는 하나다. 만들어졌는지 모르는 것이 있으면 알게 될 때까지 기다린다")
    fun createsOnceTogether() {
        val issues: List<FiledIssue> = List(4) { append("하나", taskId = "tsk_$it") }
        val barrier = CyclicBarrier(issues.size)
        val pool: ExecutorService = Executors.newFixedThreadPool(issues.size)
        try {
            pool.invokeAll(issues.map { issue -> Callable { barrier.await(); filer.file(issue) } }).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        filer.fileAll()
        assertEquals(1, gitHub.issues.size)
        assertEquals(listOf("DUPLICATE null 101", "DUPLICATE null 101", "DUPLICATE null 101", "FILED 101 null"), issues.map { describe(it) }.sorted())

        val unknown: FiledIssue = append("둘")
        gitHub.afterCreateIssue = { false }
        filer.file(unknown)
        gitHub.afterCreateIssue = { true }
        gitHub.issueListLag = Duration.ofHours(1)
        val waiting: FiledIssue = append("둘", screen = true)
        assertEquals("PENDING null null", describe(filer.file(waiting)))
        gitHub.issueListLag = Duration.ZERO
        now = now.plusSeconds(300)
        filer.fileAll()
        assertEquals(listOf("FILED 102 null", "DUPLICATE null 102"), listOf(unknown, waiting).map { describe(it) })
        // 화면에서 적고 기다리던 것이 중복으로 끝났으면 이슈의 화면에서 알린다.
        assertEquals(listOf(waiting.id), filedIssueRepository.findUnfiled(project.id, now.minusSeconds(60), 20).map { it.id })
        // 적은 자리에서 바로 알린 것은 넣지 않는다.
        assertEquals("DUPLICATE null 102", describe(filer.file(append("둘", screen = true))))
        assertEquals(emptyList<FiledIssue>(), filedIssueRepository.findUnfiled(project.id, now.minusSeconds(60), 20))
        assertEquals(emptyList<FiledIssue>(), filedIssueRepository.findUnfiled(project.id, now.plusSeconds(60), 20))
    }

    @Test
    @DisplayName("GitHub가 거절하면 작업에서 발견한 것은 세 번, 화면에서 적은 것은 한 번 해 보고 이유를 남긴다. 하나가 거절돼도 다른 것은 한다")
    fun countsRefusals() {
        val work: FiledIssue = append("하나")
        val screen: FiledIssue = append("둘", screen = true)
        gitHub.issueFailure = 410
        filer.fileAll()
        assertEquals(listOf("PENDING", "REFUSED"), listOf(work, screen).map { saved(it).status.name })
        assertTrue("Issues를 켜 주세요" in saved(screen).reason!!)
        repeat(3) { filer.fileAll() }
        assertEquals("REFUSED", saved(work).status.name)
        assertEquals(4, requests.count { it == CREATE })

        gitHub.issueFailure = null
        // 거절된 것과 제목이 같아도 새로 적은 것은 등록한다.
        assertEquals("FILED 101 null", describe(filer.file(append("둘", screen = true))))
    }

    @Test
    @DisplayName("이슈의 목록을 읽지 못하면 같은 것이 있는지 몰라 만들지 않는다. 닿지 않은 것이면 기다리고, 권한이 없으면 이유를 남긴다")
    fun waitsForList() {
        val issue: FiledIssue = append("하나")
        gitHub.intercept = { exchange -> (exchange.requestMethod == "POST").also { if (!it) exchange.close() } }
        repeat(5) { filer.fileAll() }
        assertEquals("PENDING null null 0", "${describe(issue)} ${saved(issue).issue.refusals}")

        gitHub.intercept = { exchange -> (exchange.requestMethod == "POST").also { if (!it) { exchange.sendResponseHeaders(410, -1); exchange.close() } } }
        repeat(3) { filer.fileAll() }
        assertEquals("REFUSED", saved(issue).status.name)
        assertEquals(0, gitHub.issues.size)
    }

    @Test
    @DisplayName("막힌 프로젝트에는 쓰지 않고, 풀리면 이어서 한다. 목표의 이슈와 번호가 겹치지 않는다")
    fun holdsBlocked() {
        val issue: FiledIssue = append("하나")
        jdbcClient.sql("update project set state = 'BLOCKED' where id = ?").param(project.id.value).update()
        assertEquals(FiledIssueStatus.PENDING, filer.file(issue).status)
        assertEquals(emptyList<String>(), requests)
        jdbcClient.sql("update project set state = 'READY' where id = ?").param(project.id.value).update()
        filer.fileAll()
        assertEquals("FILED 101 null", describe(issue))
    }

    @Test
    @DisplayName("DB를 백업에서 되살렸으면 등록하지 않은 것도 GitHub에서 먼저 찾는다. 백업한 뒤에 만든 이슈를 또 만들지 않는다")
    fun findsAfterRestoration() {
        val issue: FiledIssue = append("하나")
        filer.file(issue)
        gitHub.titles[101] = "사람이 바꾼 제목"
        jdbcClient.sql("update filed_issue set status = 'PENDING', issue_number = null, issue_requested_at = null, settled_at = null").update()
        val fresh: FiledIssue = append("둘")
        filedIssueRepository.doubtAll()

        filer.fileAll()
        assertEquals(listOf("PENDING null null", "PENDING null null"), listOf(issue, fresh).map { describe(it) })
        now = now.plusSeconds(301)
        filer.fileAll()
        assertEquals(listOf("FILED 101 null", "FILED 102 null"), listOf(issue, fresh).map { describe(it) })
    }

    private fun append(title: String, screen: Boolean = false, depth: Int = if (screen) 0 else 1, taskId: String = "tsk_1"): FiledIssue {
        val source: IssueSource = if (screen) IssueSource.Screen(viewer.userId, viewer.login) else IssueSource.Work(TaskId(taskId), AttemptId("att_1"), 7)
        val draft: IssueDraft = checkNotNull(filedIssueWriter.draft(title, "본문", if (screen) emptyList() else listOf("src/A.kt:3 여기")))
        now = now.plusMillis(1)
        return FiledIssue.of(project.id, draft, source, depth, now).also { filedIssueRepository.append(it) }
    }

    private fun saved(issue: FiledIssue): FiledIssue = checkNotNull(filedIssueRepository.find(issue.id))

    private fun describe(issue: FiledIssue): String = saved(issue).let { "${it.status} ${it.issue.number} ${it.duplicateOf}" }

    // 받은 요청을 적는다.
    private fun listen() {
        gitHub.intercept = { exchange: HttpExchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path}"
            true
        }
    }

    private class Crash : RuntimeException()

    companion object {
        private const val CREATE = "POST /repos/octo/sample/issues"
    }
}
