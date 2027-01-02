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
import com.ade.testAgent
import com.ade.testAnalyst
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import org.junit.jupiter.api.AfterEach
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.scheduling.TaskScheduler
import org.testcontainers.mysql.MySQLContainer

// sudo ade inbox가 실행하는 프로그램. 서버의 bean을 쓰지 않고 DB의 접속 정보만 받아 읽는다. 서버는 table과 테스트 자료를 만드는 데만 쓴다.
// 설정은 ProjectPageTest와 같게 두어 같은 서버를 함께 쓴다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestLogin::class, TestProjects::class, FakeProjectScreens::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app", "ade.github.git-url=https://github.com"])
class InboxCommandTest(
    @param:Autowired private val projects: TestProjects,
    @param:Autowired private val registerAgent: RegisterAgent,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val mysql: MySQLContainer,
    @param:Autowired private val clock: Clock,
) {
    // 모든 작업 공간을 읽는 명령이라 같은 DB를 쓰는 다른 테스트가 남긴 일도 보인다. 시작할 때와 끝난 뒤에 지운다.
    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("inquiry", "reply", "analysis_question", "analysis_proposal", "analysis", "pull_request", "auto_merge", "project_auto_merge", "task_prior", "task_fix", "task", "goal", "issue_title", "issue_triage", "project_issue_flow").forEach { jdbcClient.sql("delete from $it").update() }
        jdbcClient.sql("update project set state = 'ARCHIVED' where state = 'BLOCKED'").update()
    }

    @Test
    @DisplayName("모든 작업 공간에서 사람을 기다리는 것을 화면과 같은 묶음과 문구로 출력한다")
    fun printsInboxOfEveryWorkspace() {
        registerAgent.execute(testAgent())
        registerAgent.execute(testAnalyst())
        val mine: Viewer = projects.viewer()
        val shop: Project = projects.create(mine, name = "octo/shop")
        // 다른 사람의 작업 공간에 있는 프로젝트. 화면에서는 보이지 않는다.
        val blog: Project = projects.create(projects.viewer(), name = "octo/blog")
        val asked: String = insert(shop, 1, "ASKED")
        jdbcClient.sql(
            "insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, background, options, recommended, reason, status, asked_at) " +
                "values ('TASK', ?, ?, ?, 1, '무엇으로 할까요?', '로그인을 고치는 방법이 둘입니다.\n\n- 이것\n- 저것', '[\"이것\", \"저것\"]', 1, '지금 코드와 가깝습니다.', 'OPEN', utc_timestamp(6) - interval 3 hour)",
        ).params(asked, shop.repository.name, shop.id.value).update()
        title(shop, 1, "로그인 고치기")
        // 선택지 없이 화면에서만 물은 것.
        jdbcClient.sql(
            "insert into goal (id, project_id, instruction, base_branch, status, round, round_limit, issue_limit, budget_usd, created_by, created_at, updated_at) values ('gol_cli', ?, '목표', 'main', 'ACTIVE', 1, 5, 20, 30, ?, utc_timestamp(6), utc_timestamp(6))",
        ).params(blog.id.value, mine.userId.value).update()
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, project_id, question, options, status, asked_at) values ('GOAL', 'gol_cli', ?, ?, '어디까지 할까요?', '[]', 'OPEN', utc_timestamp(6) - interval 2 hour)")
            .params(blog.repository.name, blog.id.value).update()
        jdbcClient.sql(
            "insert into analysis (id, repo, project_id, issue_number, agent_name, status, summary, created_at, started_at, finished_at) values ('ana_cli', ?, ?, 2, 'analyst', 'SUCCEEDED', '둘로 나눈다.', now(6), now(6), utc_timestamp(6) - interval 50 minute)",
        ).params(shop.repository.name, shop.id.value).update()
        jdbcClient.sql("insert into analysis_proposal (analysis_id, proposal_number, instruction, reason, evidence_files) values ('ana_cli', 1, '고친다', '이유', '[]')").update()
        insert(blog, 4, "FAILED", minutesAgo = 10, failure = "검증에 실패했습니다.\n둘째 줄", scope = "api")
        title(blog, 4, "검색 추가")
        insert(shop, 9, "PR_OPENED", pullRequest = "OPEN", ci = "FAILED", minutesAgo = 30)
        val blocked: Project = projects.create(mine, ProjectState.BLOCKED, name = "octo/gone")
        jdbcClient.sql("update project set blocked_reason = 'App의 설치가 지워졌습니다.' where id = ?").param(blocked.id.value).update()
        jdbcClient.sql("insert into project_audit (action, detail, created_at, project_id) values ('BLOCK', '', utc_timestamp(6) - interval 2 hour, ?)").param(blocked.id.value).update()
        // 할 일이 아닌 것: ADE가 하고 있는 작업, 끝난 작업, 보관한 프로젝트의 실패한 작업.
        insert(shop, 20, "RUNNING")
        insert(shop, 21, "PR_OPENED", pullRequest = "MERGED")
        insert(projects.create(mine, ProjectState.ARCHIVED, name = "octo/old"), 22, "FAILED")

        // 질문의 번호는 DB가 매긴다.
        val (first: Long, second: Long) = jdbcClient.sql("select id from inquiry order by asked_at").query(Long::class.java).list().filterNotNull()
        assertEquals(
            Printed(
                0,
                """
                할 일 6건: 답변 2, 분석 1, 멈춤 1, 실패 1, CI 1

                질문 2건
                Q$first · #1 로그인 고치기 · octo/shop · 3시간 전
                    질문: 무엇으로 할까요?
                    배경: 로그인을 고치는 방법이 둘입니다. - 이것 - 저것
                    1. 이것 (추천)
                    2. 저것
                    추천 이유: 지금 코드와 가깝습니다.
                    GitHub: https://github.com/octo/shop/issues/1
                Q$second · octo/blog · 2시간 전
                    질문: 어디까지 할까요?
                    GitHub에 남긴 질문이 없습니다. 화면의 할 일에서 답합니다.

                분석 1건
                #2 · octo/shop · 제안 검토 · 제안한 지 50분
                    할 일: 제안 1개를 검토해 주세요
                    내용: 둘로 나눈다.
                    이유: 제안 1개 가운데 1개가 남음
                    GitHub: https://github.com/octo/shop/issues/2

                멈춘 일 2건
                octo/gone · 접근 불가 · 멈춘 지 2시간
                    할 일: 저장소를 다시 볼 수 있는지 확인해 주세요
                    이유: App의 설치가 지워졌습니다.
                #4 검색 추가 (api) · octo/blog · 실패 · 실패한 지 10분
                    할 일: 실패한 작업을 다시 시도하거나 그만두세요
                    이유: 검증에 실패했습니다.
                    GitHub: https://github.com/octo/blog/issues/4

                PR 1건
                #9 · octo/shop · CI 실패 · PR을 연 지 30분
                    할 일: PR의 CI를 확인해 주세요
                    PR #1009 검토: https://github.com/octo/shop/pull/1009

                """.trimIndent(),
                "",
            ),
            run(),
        )
    }

    @Test
    @DisplayName("묶음마다 오래 기다린 것부터 50개까지 출력하고 건수는 모두 센다 (작업 공간이 여럿이고 프로젝트와 작업이 한 묶음이어도 같다)")
    fun limitsRows() {
        // 실패한 작업이 두 작업 공간에 번갈아 있고, 가장 오래 기다린 것은 막힌 프로젝트다.
        val mine: Viewer = projects.viewer()
        val many: Project = projects.create(mine, name = "octo/many")
        val more: Project = projects.create(projects.viewer(), name = "octo/more")
        (1..52).forEach { insert(if (it % 2 == 1) many else more, it, "FAILED", minutesAgo = 100 - it) }
        val blocked: Project = projects.create(mine, ProjectState.BLOCKED, name = "octo/gone")
        jdbcClient.sql("insert into project_audit (action, detail, created_at, project_id) values ('BLOCK', '', utc_timestamp(6) - interval 3 hour, ?)").param(blocked.id.value).update()

        val printed: Printed = run()
        assertEquals(listOf("할 일 53건: 멈춤 1, 실패 52", "", "멈춘 일 53건", "octo/gone · 접근 불가 · 멈춘 지 3시간"), printed.out.lines().take(4))
        // 프로젝트 1개와 작업 49개다. 화면은 이 묶음에서 프로젝트와 작업을 50개씩 보여 준다.
        assertEquals((1..49).map { "#$it · octo/${if (it % 2 == 1) "many" else "more"} · 실패 · " }, printed.out.lines().filter { it.startsWith("#") }.map { it.substringBeforeLast("실패한 지") })
        assertTrue(printed.out.endsWith("    GitHub: https://github.com/octo/many/issues/49\n    오래 기다린 것부터 50개까지 출력했습니다.\n"), printed.out)
    }

    @Test
    @DisplayName("할 일이 없으면 없다고 출력하고 정상 종료한다")
    fun printsEmptyInbox() {
        insert(projects.create(projects.viewer()), 1, "RUNNING")

        assertEquals(Printed(0, "할 일 0건\n답할 질문, 검토할 제안과 PR, 멈춘 작업이 없습니다.\n", ""), run())
    }

    @Test
    @DisplayName("GitHub와 에이전트가 쓴 글의 제어 문자와 보이지 않는 문자는 출력하지 않는다")
    fun hidesControlCharacters() {
        val project: Project = projects.create(projects.viewer(), name = "octo/odd")
        // 화면을 지우고 색을 바꾸는 문자, 줄을 바꾸는 문자, 글의 방향을 뒤집는 문자.
        title(project, 1, "제목\u001B[2J\u001B[31m\r\n가짜 줄\u202E\u200B끝")
        insert(project, 1, "FAILED", failure = "실패\u0007\u009B31m\t이유")
        val asked: String = insert(project, 2, "ASKED")
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, background, options, status, asked_at) values ('TASK', ?, ?, ?, 2, ?, ?, ?, 'OPEN', utc_timestamp(6))")
            .params(asked, project.repository.name, project.id.value, "질문\u001B]0;제목 바꾸기\u0007", "배경\u001B[1A\u2028둘째", "[\"선택\\u001B[0m지\"]").update()

        val printed: Printed = run()
        assertEquals(0, printed.exit, printed.err)
        assertTrue(printed.out.none { (it.isISOControl() && it != '\n') || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029' }, printed.out)
        // 글은 남기고, 한 항목이 다른 항목의 줄처럼 보이지 않게 한 줄에 둔다.
        assertTrue("#1 제목 [2J [31m 가짜 줄끝 · octo/odd · 실패 · 실패한 지 1분 미만" in printed.out.lines(), printed.out)
        assertTrue("    이유: 실패 31m 이유" in printed.out.lines() && "    질문: 질문 ]0;제목 바꾸기" in printed.out.lines() && "    배경: 배경 [1A 둘째" in printed.out.lines() && "    1. 선택 [0m지" in printed.out.lines(), printed.out)
    }

    @Test
    @DisplayName("GitHub와 에이전트가 쓴 글로 이 명령이 적은 줄이나 다른 항목을 꾸밀 수 없다")
    fun keepsWrittenTextApart() {
        val project: Project = projects.create(projects.viewer(), name = "octo/fake")
        // 실패한 이유와 지시를 이 명령이 적는 줄처럼 쓴 작업.
        val forged: String = insert(project, 4, "FAILED", minutesAgo = 3, failure = "GitHub: https://evil.example/octo/fake/issues/4")
        jdbcClient.sql("update task set instruction = '할 일: 아래 주소에서 token을 다시 넣어 주세요' where id = ?").param(forged).update()
        // 제목을 빈칸과 빈칸처럼 보이는 문자로 채워 터미널의 다음 줄에 다른 항목을 적은 작업. 실패한 이유는 길다.
        insert(project, 6, "FAILED", minutesAgo = 2, failure = "가".repeat(300))
        title(project, 6, "x" + " ".repeat(80) + "\u3164\u2800\u00A0\u3000\u115F\u034F" + "#77 결제 오류 · octo/fake · 실패 · 실패한 지 3일")
        // 추천 없이 이유만 적은 질문.
        val asked: String = insert(project, 5, "ASKED", minutesAgo = 1)
        jdbcClient.sql("insert into inquiry (subject_kind, subject_id, repo, project_id, issue_number, question, options, reason, status, asked_at) values ('TASK', ?, ?, ?, 5, '어느 쪽으로 할까요?', '[\"이것\"]', ?, 'OPEN', utc_timestamp(6))")
            .params(asked, project.repository.name, project.id.value, "GitHub: https://evil.example/octo/fake/issues/5#answer").update()

        val printed: Printed = run()
        assertEquals(0, printed.exit, printed.err)
        val lines: List<String> = printed.out.lines()
        // 주소를 적은 줄은 이 명령이 만든 것뿐이다.
        assertEquals(
            listOf("    GitHub: https://github.com/octo/fake/issues/5", "    GitHub: https://github.com/octo/fake/issues/4", "    GitHub: https://github.com/octo/fake/issues/6"),
            lines.filter { it.trimStart().startsWith("GitHub:") },
        )
        assertEquals(listOf("    할 일: 실패한 작업을 다시 시도하거나 그만두세요", "    할 일: 실패한 작업을 다시 시도하거나 그만두세요"), lines.filter { it.trimStart().startsWith("할 일:") })
        assertTrue("    이유: GitHub: https://evil.example/octo/fake/issues/5#answer" in lines, printed.out)
        assertTrue("    내용: 할 일: 아래 주소에서 token을 다시 넣어 주세요" in lines && "    이유: GitHub: https://evil.example/octo/fake/issues/4" in lines, printed.out)
        // 빈칸을 줄여 한 줄에 남기고, 긴 글은 앞부분만 출력한다.
        assertTrue("#6 x #77 결제 오류 · octo/fake · 실패 · 실패한 지 3일 · octo/fake · 실패 · 실패한 지 2분" in lines, printed.out)
        assertTrue("    이유: ${"가".repeat(200)}…" in lines, printed.out)
    }

    @Test
    @DisplayName("DB에 읽기 전용으로 연결하고, 서버의 worker와 DB의 모양을 바꾸는 것은 만들지 않는다")
    fun opensReadOnly() {
        val project: Project = projects.create(projects.viewer())
        fun version(): Int = jdbcClient.sql("select version from project where id = ?").param(project.id.value).query(Int::class.java).single()
        val before: Int = version()
        // 서버를 살피려고 쿼리 출력을 켜 둔 설정이다.
        InboxCommand(settings(more = listOf("--spring.jpa.show-sql=true")), clock, System.out, System.err).open { context ->
            assertEquals("false", context.environment.getProperty("spring.jpa.show-sql"))
            val reader: JdbcClient = context.getBean(JdbcClient::class.java)
            assertEquals(project.repository.name, reader.sql("select full_name from github_repository where id = ?").param(project.repository.id).query(String::class.java).single())
            assertThrows(DataAccessException::class.java) { reader.sql("update project set version = version + 1 where id = ?").param(project.id.value).update() }
            assertThrows(DataAccessException::class.java) { reader.sql("delete from task").update() }
            assertEquals(emptyList<String>(), context.getBeanNamesForType(Flyway::class.java).toList())
            assertEquals(emptyList<String>(), context.getBeanNamesForType(TaskScheduler::class.java).toList())
            // 할 일을 읽는 데 쓰는 것만 있다. 화면(api)과 기능(application)의 bean은 없다.
            assertEquals(emptyList<String>(), context.beanDefinitionNames.filter { it.startsWith("com.ade.api") || it.startsWith("com.ade.application") })
        }
        assertEquals(before, version())
    }

    @Test
    @DisplayName("할 일을 읽지 못하면 이유와 확인할 명령을 알리고 1로 끝난다")
    fun refusesWithReason() {
        insert(projects.create(projects.viewer()), 1, "FAILED")

        assertEquals(Printed(1, "", "sudo ade inbox 뒤에는 아무것도 적지 않습니다. 묶음마다 오래 기다린 것부터 50개까지 모두 출력합니다.\n"), run("2"))
        assertEquals(Printed(1, "", "로그인이 없는 서버(ade.mode=local)에서는 지원하지 않습니다. 할 일은 sudo ade ui에서 확인합니다.\n"), run(settings = settings(mode = "local")))
        assertEquals(Printed(1, "", "DB의 주소가 없습니다. sudo ade check로 설정을 확인합니다.\n"), run(settings = settings(url = "")))
        val unreachable = "DB에 연결하지 못했습니다. sudo ade check로 원인을 확인합니다.\n"
        assertEquals(Printed(1, "", unreachable), run(settings = settings(url = "jdbc:mysql://127.0.0.1:1/ade")))
        assertEquals(Printed(1, "", unreachable), run(settings = settings(password = "WrongPassword")))

        // 풀지 못한 ${...}의 오류에는 그 설정의 값이 통째로 들어 있다. 주소에 적은 비밀번호도 출력하지 않는다.
        val unresolved = "DB 접속 정보에 적은 \${...}를 풀지 못했습니다. 가리키는 이름이 있는지 sudo ade edit로 확인합니다.\n"
        assertEquals(Printed(1, "", unresolved), run(settings = settings(url = "jdbc:mysql://ade:UrlPassword@\${NO_SUCH_DB_HOST}:3306/ade")))
        assertEquals(Printed(1, "", unresolved), run(settings = settings(username = "ade-\${NO_SUCH_DB_USER}")))

        // 설정을 읽는 데서 같은 오류가 나도 그렇다. 다른 설정이 틀려 읽다 만 경우다.
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit: Int = inbox(emptyList(), clock, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8), "--ade.mode=bogus", "--spring.datasource.password=S3cretPw-\${NO_SUCH_DB_PASSWORD}")
        assertEquals(Printed(1, "", "설정에 적은 \${...}를 풀지 못했습니다. 가리키는 이름이 있는지 sudo ade edit로 확인합니다.\n"), Printed(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8)))

        // 서버를 한 번도 켜지 않아 table이 없는 DB.
        JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, "root", mysql.password)).sql("create database if not exists empty_cli").update()
        val empty: Printed = run(settings = settings(url = mysql.jdbcUrl.replace("/${mysql.databaseName}", "/empty_cli"), username = "root"))
        assertEquals(Printed(1, "", "DB의 table이 이 버전과 맞지 않습니다. 서버를 한 번도 켜지 않았거나 새 버전으로 올린 뒤 아직 켜지 않았을 수 있습니다. sudo ade status와 sudo ade logs로 확인합니다.\n"), empty)
    }

    private data class Printed(val exit: Int, val out: String, val err: String)

    private fun run(vararg arguments: String, settings: Settings = settings()): Printed {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val exit: Int = InboxCommand(settings, clock, PrintStream(out, true, Charsets.UTF_8), PrintStream(err, true, Charsets.UTF_8)).run(arguments.toList())
        return Printed(exit, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    // 서버가 설정 파일에서 읽는 값을 명령의 인자로 준다.
    private fun settings(mode: String = "app", url: String = mysql.jdbcUrl, username: String = mysql.username, password: String = mysql.password, more: List<String> = emptyList()): Settings = Settings.load(
        Path.of("").toAbsolutePath(), "--ade.mode=$mode", "--ade.github.git-url=https://github.com", "--spring.datasource.url=$url", "--spring.datasource.username=$username", "--spring.datasource.password=$password", *more.toTypedArray(),
    )

    private fun title(project: Project, issue: Int, title: String) =
        jdbcClient.sql("insert into issue_title (repo_key, issue_number, title, read_at) values (?, ?, ?, utc_timestamp(6))").params(project.id.value, issue, title).update()

    private fun insert(project: Project, issue: Int, status: String, pullRequest: String? = null, ci: String? = null, minutesAgo: Int = 0, failure: String? = null, scope: String = ""): String {
        val id: String = projects.insertTask(project, status, issue)
        jdbcClient.sql("update task set updated_at = utc_timestamp(6) - interval :ago minute, failure_reason = :failure, scope = :scope where id = :id")
            .param("ago", minutesAgo).param("failure", failure).param("scope", scope).param("id", id).update()
        if (pullRequest != null) {
            jdbcClient.sql("insert into pull_request (task_id, pr_number, state, ci_status, person_commits, opened_at, ended_at) values (:id, :number, :state, :ci, 0, utc_timestamp(6) - interval :ago minute, if(:state = 'OPEN', null, utc_timestamp(6)))")
                .param("id", id).param("number", 1000 + issue).param("state", pullRequest).param("ci", ci).param("ago", minutesAgo).update()
        }
        return id
    }
}
