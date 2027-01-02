package com.ade.cli

import com.ade.FakeProjectScreens
import com.ade.MySqlTestConfiguration
import com.ade.TestLogin
import com.ade.TestProjects
import com.ade.application.RegisterAgent
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.Viewer
import com.ade.preflight.Settings
import com.ade.testAnalyst
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// sudo ade queue가 실행하는 프로그램. 서버의 bean을 쓰지 않고 DB의 접속 정보만 받아 읽는다. 서버는 table과 테스트 자료를 만드는 데만 쓴다.
// 설정은 ProjectPageTest와 같게 두어 같은 서버를 함께 쓴다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class QueueCommandTest(
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val mysql: MySQLContainer,
) {
    private val clock: Clock = Clock.fixed(Instant.parse("2027-01-02T03:00:00Z"), ZoneOffset.UTC)

    // 모든 작업 공간을 읽는 명령이라 같은 DB를 쓰는 다른 테스트가 남긴 일도 보인다. 시작할 때와 끝난 뒤에 지운다.
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("issue_triage", "project_issue_flow", "analysis", "pull_request", "task_fix", "task", "agent_version", "agent").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("모든 작업 공간의 실행 중, 대기 중인 일을 화면과 같은 기준과 문구로 출력한다")
    fun printsQueueOfEveryWorkspace() {
        registerAgent.execute(testAnalyst())
        val mine: Viewer = projects.viewer()
        val shop: Project = projects.create(mine, name = "octo/shop")
        // 다른 사람의 작업 공간에 있는 프로젝트. 화면에서는 보이지 않는다.
        val blog: Project = projects.create(projects.viewer(), name = "octo/blog")
        insertTask(shop, "QUEUED", 1, "2027-01-02 02:00:00")
        val review: String = insertTask(blog, "RUNNING", 2, "2027-01-02 01:00:00")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at) values (?, 20, 'OPEN', 0, '2027-01-02 02:30:00')").param(review).update()
        jdbcClient.sql("update task set fix_number = 1 where id = ?").param(review).update()
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, reviewer, created_at) values (?, 1, 'MERGE_REVIEW', 'c1', 'reviewer', '2027-01-02 02:57:00')").param(review).update()
        jdbcClient.sql("insert into analysis (id, repo, project_id, issue_number, agent_name, status, created_at) values ('ana_cli', 'octo/shop', ?, 3, 'analyst', 'RUNNING', '2027-01-02 02:50:00')").param(shop.id.value).update()
        jdbcClient.sql("insert into project_issue_flow (project_id, mode, since, updated_at) values (?, 'TRIAGE', '2027-01-01 00:00:00', '2027-01-01 00:00:00')").param(blog.id.value).update()
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, created_at, next_attempt_at) values ('tri_cli', ?, 'octo/blog', 4, 'owner', true, 'WAITING', '2027-01-02 02:59:30', '2027-01-02 03:30:00')")
            .param(blog.id.value).update()
        // 화면의 대기열에서 제외하는 것: 끝난 작업, 보관한 프로젝트의 작업, 이슈 자동 처리를 켜지 않은 프로젝트의 분류.
        insertTask(shop, "FAILED", 6, "2027-01-02 02:10:00")
        insertTask(projects.create(mine, ProjectState.ARCHIVED, name = "octo/old"), "QUEUED", 10, "2027-01-02 02:20:00")
        jdbcClient.sql("insert into issue_triage (id, project_id, repo, issue_number, author, trusted, status, created_at) values ('tri_off', ?, 'octo/shop', 5, 'owner', true, 'WAITING', '2027-01-02 02:40:00')").param(shop.id.value).update()

        val retry: String = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(Instant.parse("2027-01-02T03:30:00Z").atZone(ZoneId.systemDefault()))
        assertEquals(
            Printed(
                0,
                """
                실행 중 2건, 대기 중 2건

                실행 중  분석 · 이슈 #3 · octo/shop · 10분 전 접수
                실행 중  병합 전 리뷰 · PR #20 · octo/blog · 3분 전 접수
                대기 중  구현 · 이슈 #1 · octo/shop · 1시간 전 접수
                대기 중  분류 · 이슈 #4 · octo/blog · 방금 접수 · $retry 이후 재시도 가능

                재시도 시각은 서버의 시간대(${ZoneId.systemDefault().id}) 기준입니다.

                """.trimIndent(),
                "",
            ),
            run(),
        )
    }

    @Test
    @DisplayName("화면과 같이 30건씩 나눠 출력하고 다음 쪽을 보는 명령을 안내한다")
    fun printsByPage() {
        val project: Project = projects.create(projects.viewer(), name = "octo/many")
        repeat(31) { insertTask(project, "QUEUED", it + 1, "2027-01-02 02:%02d:00".format(it)) }

        val first: Printed = run()
        assertEquals(listOf("실행 중 0건, 대기 중 31건", "", "대기 중  구현 · 이슈 #1 · octo/many · 1시간 전 접수"), first.out.lines().take(3))
        assertEquals(30, first.out.lines().count { it.startsWith("대기 중  ") })
        assertTrue(first.out.endsWith("\n\n다음 쪽은 sudo ade queue 2로 확인합니다.\n"), first.out)

        assertEquals(Printed(0, "실행 중 0건, 대기 중 31건\n\n대기 중  구현 · 이슈 #31 · octo/many · 30분 전 접수\n", ""), run("2"))
        // 없는 쪽은 화면처럼 첫 쪽을 보여 주고, 그 사실을 알린다.
        val beyond: Printed = run("3")
        assertEquals(listOf("실행 중 0건, 대기 중 31건", "", "3쪽이 없어 첫 쪽을 표시합니다.", "", "대기 중  구현 · 이슈 #1 · octo/many · 1시간 전 접수"), beyond.out.lines().take(5))
        assertEquals(first.out.lines().drop(2), beyond.out.lines().drop(4))
    }

    @Test
    @DisplayName("대기 중이거나 실행 중인 일이 없으면 없다고 출력하고 정상 종료한다")
    fun printsEmptyQueue() {
        insertTask(projects.create(projects.viewer()), "PR_OPENED", 1, "2027-01-02 02:00:00")

        assertEquals(Printed(0, "실행 중 0건, 대기 중 0건\n대기 중이거나 실행 중인 일이 없습니다.\n", ""), run())
        assertEquals(Printed(0, "실행 중 0건, 대기 중 0건\n대기 중이거나 실행 중인 일이 없습니다.\n", ""), run("2"))
    }

    @Test
    @DisplayName("대기열을 읽지 못하면 이유와 확인할 명령을 알리고 1로 끝난다")
    fun refusesWithReason() {
        insertTask(projects.create(projects.viewer()), "QUEUED", 1, "2027-01-02 02:00:00")

        listOf(listOf("0"), listOf("-1"), listOf("둘"), listOf("1", "2")).forEach {
            assertEquals(Printed(1, "", "쪽 번호는 1 이상의 숫자로 적습니다. 예: sudo ade queue 2\n"), run(*it.toTypedArray()))
        }
        assertEquals(
            Printed(1, "", "로그인이 없는 서버(ade.mode=local)에는 프로젝트별 작업 대기열이 없습니다. 작업 현황은 sudo ade ui에서 확인합니다.\n"),
            run(settings = settings(mode = "local")),
        )
        assertEquals(Printed(1, "", "DB의 주소가 없습니다. sudo ade check로 설정을 확인합니다.\n"), run(settings = settings(url = "")))
        assertEquals(Printed(1, "", "DB에 연결하지 못했습니다. sudo ade check로 원인을 확인합니다.\n"), run(settings = settings(url = "jdbc:mysql://127.0.0.1:1/ade")))

        // 풀지 못한 ${...}의 오류에는 그 설정의 값이 통째로 들어 있다. 주소에 적은 비밀번호도 출력하지 않는다.
        val unresolved = "DB 접속 정보에 적은 \${...}를 풀지 못했습니다. 가리키는 이름이 있는지 sudo ade edit로 확인합니다.\n"
        assertEquals(Printed(1, "", unresolved), run(settings = settings(url = "jdbc:mysql://ade:UrlPassword@\${NO_SUCH_DB_HOST}:3306/ade")))
        assertEquals(Printed(1, "", unresolved), run(settings = settings(username = "ade-\${NO_SUCH_DB_USER}")))

        // 서버를 한 번도 켜지 않아 table이 없는 DB.
        JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, "root", mysql.password)).sql("create database if not exists empty_cli").update()
        val empty: Printed = run(settings = settings(url = mysql.jdbcUrl.replace("/${mysql.databaseName}", "/empty_cli"), username = "root"))
        assertEquals(1, empty.exit)
        assertEquals("", empty.out)
        assertTrue(empty.err.startsWith("대기열을 읽지 못했습니다(BadSqlGrammarException). "), empty.err)
        // 오류의 설명에 든 쿼리와 주소는 출력하지 않는다.
        assertTrue("select" !in empty.err && "jdbc:" !in empty.err, empty.err)
    }

    private data class Printed(val exit: Int, val out: String, val err: String)

    private fun run(vararg arguments: String, settings: Settings = settings()): Printed {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit: Int = QueueCommand(settings, clock, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8)).run(arguments.toList())
        return Printed(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    // 서버가 설정 파일에서 읽는 값을 명령의 인자로 준다.
    private fun settings(mode: String = "app", url: String = mysql.jdbcUrl, username: String = mysql.username): Settings = Settings.load(
        Path.of("").toAbsolutePath(), "--ade.mode=$mode", "--spring.datasource.url=$url", "--spring.datasource.username=$username", "--spring.datasource.password=${mysql.password}",
    )

    // createdAt은 UTC의 시각이다.
    private fun insertTask(project: Project, status: String, issue: Int, createdAt: String): String {
        val id: String = projects.insertTask(project, status, issue)
        jdbcClient.sql("update task set created_at = ? where id = ?").params(createdAt, id).update()
        return id
    }
}
