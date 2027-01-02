package com.ade.cli

import ch.qos.logback.classic.LoggerContext
import com.ade.AdeConfiguration
import com.ade.ClockConfiguration
import com.ade.api.ui.InboxPage
import com.ade.api.ui.InboxRow
import com.ade.api.ui.ProjectMark
import com.ade.api.ui.QuestionItem
import com.ade.api.ui.Times
import com.ade.api.ui.reasonsOf
import com.ade.domain.AdeMode
import com.ade.domain.AgentReader
import com.ade.domain.AutoMergeReader
import com.ade.domain.DatabaseProjectCatalog
import com.ade.domain.DefaultAgents
import com.ade.domain.GitHubSite
import com.ade.domain.Inbox
import com.ade.domain.InboxCounts
import com.ade.domain.InboxReader
import com.ade.domain.IssueTitles
import com.ade.domain.PriorTaskReader
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.TaskSummaryReader
import com.ade.domain.WorkspaceId
import com.ade.preflight.Settings
import com.ade.storage.AgentRepository
import com.ade.storage.AutoMergeRepository
import com.ade.storage.InboxRepository
import com.ade.storage.InquiryRepository
import com.ade.storage.IssueAssignmentRepository
import com.ade.storage.IssueTitleRepository
import com.ade.storage.ProjectRepository
import com.ade.storage.ProjectWorkRepository
import com.ade.storage.PullRequestRepository
import com.ade.storage.TaskBoardRepository
import com.ade.storage.TaskFixRepository
import com.ade.storage.TaskRepository
import com.ade.storage.TurnRepository
import java.io.PrintStream
import java.nio.file.Path
import java.sql.SQLNonTransientConnectionException
import java.sql.SQLTransientConnectionException
import java.time.Clock
import java.util.function.Supplier
import javax.sql.DataSource
import kotlin.system.exitProcess
import org.hibernate.tool.schema.spi.SchemaManagementException
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.util.PlaceholderResolutionException
import ch.qos.logback.classic.Level as LogLevel

// 서버에 설치한 ade 명령이 실행한다: sudo ade inbox
// 화면의 할 일(/ui/inbox)과 같은 코드(InboxReader, InboxPage)로 읽고 같은 문구를 쓴다. 서버를 거치지 않고 DB를 읽기만 하므로 로그인이 필요 없고, 서버가 꺼져 있어도 조회할 수 있다.
fun main(arguments: Array<String>) {
    // library의 로그에는 설정 파일의 내용이 섞일 수 있다. 화면에는 이 명령이 출력하는 내용만 남긴다.
    (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(Logger.ROOT_LOGGER_NAME).level = LogLevel.OFF
    exitProcess(inbox(arguments.toList(), ClockConfiguration().clock(), System.out, System.err))
}

// 설정을 읽다가 난 오류도 설명은 출력하지 않는다. 풀지 못한 ${...}의 오류에는 그 설정의 값이 들어 있다. settings는 테스트가 설정을 더할 때 쓴다.
internal fun inbox(arguments: List<String>, clock: Clock, out: PrintStream, err: PrintStream, vararg settings: String): Int {
    val loaded: Settings = try {
        Settings.load(Path.of("").toAbsolutePath(), *settings)
    } catch (e: Exception) {
        err.println(
            if (causesOf(e).any { it is PlaceholderResolutionException }) {
                "설정에 적은 \${...}를 풀지 못했습니다. 가리키는 이름이 있는지 sudo ade edit로 확인합니다."
            } else {
                "설정을 읽지 못했습니다(${causesOf(e).last().javaClass.simpleName}). sudo ade edit로 확인합니다."
            },
        )
        return 1
    }
    return InboxCommand(loaded, clock, out, err).run(arguments)
}

private const val MAX_CAUSES = 30

private fun causesOf(e: Exception): List<Throwable> = generateSequence<Throwable>(e) { it.cause }.take(MAX_CAUSES).toList()

class InboxCommand(
    private val settings: Settings,
    private val clock: Clock,
    private val out: PrintStream,
    private val err: PrintStream,
) {
    // 서버가 설정으로 만드는 값. 서버와 같은 코드로 만든다.
    private val values = AdeConfiguration()
    private val site: GitHubSite = values.gitHubSite(settings.properties)

    // 종료 코드를 돌려준다. 할 일을 읽었으면 하나도 없어도 0이고, 읽지 못했으면 1이다.
    fun run(arguments: List<String>): Int {
        if (arguments.isNotEmpty()) return refuse("sudo ade inbox 뒤에는 아무것도 적지 않습니다. 묶음마다 오래 기다린 것부터 ${Inbox.PAGE_SIZE}개까지 모두 출력합니다.")
        if (settings.problem != null) return refuse("${settings.problem.message} sudo ade check로 설정을 확인합니다.")
        if (settings.properties.mode != AdeMode.APP) {
            return refuse("로그인이 없는 서버(ade.mode=local)에서는 지원하지 않습니다. 할 일은 sudo ade ui에서 확인합니다.")
        }
        // 어떤 오류든 설명은 출력하지 않는다. 설정에 적은 값이나 쿼리, 접속 주소가 들어 있다.
        val found: Found = try {
            val database: DataSource = connect(settings) ?: return refuse("DB의 주소가 없습니다. sudo ade check로 설정을 확인합니다.")
            // 연결되는지 먼저 본다. 아래에서 쓰는 Hibernate는 연결하지 못한 이유를 로그에만 남기고 다른 오류로 끝난다.
            JdbcClient.create(database).sql("select 1").query(Int::class.java).single()
            open { context ->
                // 화면처럼 읽는 동안 같은 시점의 기록을 본다(GetInbox).
                val transaction = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java)).apply { isReadOnly = true }
                checkNotNull(transaction.execute { read(context.getBean(ProjectRepository::class.java).findAll(), context.getBean(InboxReader::class.java)) })
            }
        } catch (e: Exception) {
            return refuse(reasonOf(e))
        }
        print(found)
        return 0
    }

    // 서버의 bean 가운데 할 일을 읽는 데 필요한 것(InboxBeans)만 만들어 넘기고, 끝나면 DB 연결을 닫는다. worker와 화면, DB의 모양을 바꾸는 Flyway는 만들지 않는다.
    internal fun <T> open(use: (ApplicationContext) -> T): T {
        val environment: ConfigurableEnvironment = settings.environment as ConfigurableEnvironment
        environment.propertySources.addFirst(MapPropertySource("ade-inbox", CONNECTION))
        return AnnotationConfigApplicationContext().use { context ->
            context.environment = environment
            context.registerBean(Clock::class.java, Supplier { clock })
            context.registerBean(AdeMode::class.java, Supplier { settings.properties.mode })
            context.registerBean(DefaultAgents::class.java, Supplier { values.defaultAgents(settings.properties) })
            context.register(InboxBeans::class.java)
            context.refresh()
            use(context)
        }
    }

    // 화면은 로그인한 사람의 작업 공간만 보여 주지만, 여기서는 모든 작업 공간을 읽는다. 이 명령을 실행하는 사람은 이미 DB를 읽을 수 있다.
    private fun read(projects: List<Project>, reader: InboxReader): Found {
        val workspaces: List<WorkspaceId> = projects.filter { it.state != ProjectState.ARCHIVED }.map { it.workspaceId }.distinct()
        val found: List<Inbox> = workspaces.map { reader.read(it) }
        // 작업 공간이 하나면 화면이 읽은 그대로다.
        val all: Inbox = found.singleOrNull() ?: merge(found)
        return Found(all.counts, InboxPage.of(all, ProjectMark.of(projects).mapKeys { it.key.value }, site, Times(clock)))
    }

    // 작업 공간이 여럿이면 묶음마다 오래 기다린 것부터 다시 늘어놓고 화면처럼 PAGE_SIZE개까지 남긴다. 수는 보이지 않는 것까지 센 것이다.
    private fun merge(found: List<Inbox>) = Inbox(
        counts = found.fold(InboxCounts.EMPTY) { sum, inbox -> sum + inbox.counts },
        questions = found.flatMap { it.questions }.sortedBy { it.inquiry.askedAt }.take(Inbox.PAGE_SIZE),
        undecided = found.flatMap { it.undecided }.sortedBy { it.changedAt }.take(Inbox.PAGE_SIZE),
        projects = found.flatMap { it.projects }.sortedBy { it.since }.take(Inbox.PAGE_SIZE),
        tasks = found.flatMap { it.tasks }.sortedBy { it.since }.take(Inbox.PAGE_SIZE),
        reviews = found.flatMap { it.reviews }.sortedBy { it.since }.take(Inbox.PAGE_SIZE),
        others = emptyList(),
    )

    private fun print(found: Found) {
        val page: InboxPage = found.page
        if (page.isEmpty) {
            say("할 일 0건")
            say("답할 질문, 검토할 제안과 PR, 멈춘 작업이 없습니다.")
            return
        }
        say("할 일 ${found.counts.total}건: ${reasonsOf(found.counts).joinToString { (reason, size) -> "$reason $size" }}")
        if (page.questions.isNotEmpty()) {
            say("")
            say("질문 ${page.questionCount}건")
            page.questions.forEach { print(it) }
            if (page.hasMoreQuestions) say(MORE)
        }
        page.groups.forEach { group ->
            say("")
            say("${group.label} ${group.count}건")
            // 멈춘 일은 프로젝트와 작업을 PAGE_SIZE개씩 읽어 합친 묶음이다. 합친 뒤에도 오래 기다린 것부터 PAGE_SIZE개만 남긴다.
            val rows: List<InboxRow> = group.rows.take(Inbox.PAGE_SIZE)
            rows.forEach { print(it) }
            if (group.count > rows.size) say(MORE)
        }
    }

    private fun print(item: QuestionItem) {
        val subject: String? = item.issue?.let { listOfNotNull(it, item.title?.let { title -> plain(title) }).joinToString(" ") }
        say(listOfNotNull(item.card.label, subject, plain(item.place.repo), item.card.asked.text).joinToString(" · "))
        detail("질문: ${plain(item.card.question)}")
        item.card.background?.let { detail("배경: ${brief(it.source)}") }
        item.card.options.forEach { detail("${it.number}. ${plain(it.label)}") }
        // 추천한 선택지가 있으면 화면의 글이 "추천 이유: "로 시작한다.
        val recommended: Boolean = item.card.options.any { it.label != it.text }
        item.card.reason?.let { detail(if (recommended) brief(it) else "이유: ${brief(it)}") }
        detail(item.card.issueHref?.let { "GitHub: $it" } ?: "GitHub에 남긴 질문이 없습니다. 화면의 할 일에서 답합니다.")
    }

    private fun print(row: InboxRow) {
        // 프로젝트의 줄에는 이슈가 없다. 저장소의 이름이 곧 무엇인지다.
        val subject: String? = row.number?.let { listOfNotNull(it, row.title?.let { title -> plain(title) }, row.scope?.let { scope -> "(${plain(scope)})" }).joinToString(" ") }
        say(listOfNotNull(subject, plain(row.place.repo), row.badges.joinToString(", ") { it.label }.ifEmpty { null }, row.since.text).joinToString(" · "))
        detail("할 일: ${row.ask}")
        row.line?.let { detail("내용: ${brief(it)}") }
        row.note?.let { detail("이유: ${brief(it)}") }
        // 화면의 버튼 가운데 GitHub로 가는 것만 주소를 적는다. 없으면 이슈의 주소다.
        val links: List<String> = row.actions.filter { it.external }.map { "${it.label}: ${it.href}" }
        links.ifEmpty { listOfNotNull(row.number?.removePrefix("#")?.toIntOrNull()?.let { "GitHub: ${site.issue(row.place.repo, it)}" }) }.forEach { detail(it) }
    }

    // 들여 쓴 줄은 모두 이 명령이 붙인 이름("할 일: ", "GitHub: ")으로 시작한다. 글이 "GitHub: "로 시작해도 이 명령이 적은 주소처럼 보이지 않는다.
    private fun detail(text: String) = say("    $text")

    // 제목과 질문, 실패한 이유는 GitHub와 에이전트가 쓴 글이다. 터미널을 움직이는 제어 문자와 글의 방향을 바꾸는 문자는 출력하지 않는다.
    private fun say(line: String) = out.println(line.replace(CONTROLS, " ").replace(HIDDEN, ""))

    // 글 하나를 한 줄로 만든다. 줄바꿈과 이어진 빈칸, 빈칸처럼 보이는 문자는 빈칸 하나로 줄인다. 빈칸으로 줄을 채워 다음 줄을 다른 항목처럼 꾸미지 못한다.
    private fun plain(text: String): String = text.replace(CONTROLS, " ").replace(HIDDEN, "").replace(BLANKS, " ").trim()

    // 긴 글은 앞부분만 보여 준다. 전체는 GitHub의 댓글이나 화면에 있다.
    private fun brief(text: String): String {
        val line: String = plain(text)
        return if (line.length <= BRIEF_LENGTH) line else line.take(BRIEF_LENGTH).dropLastWhile { it.isHighSurrogate() } + "…"
    }

    private fun reasonOf(e: Exception): String {
        val causes: List<Throwable> = causesOf(e)
        return when {
            causes.any { it is PlaceholderResolutionException } -> "DB 접속 정보에 적은 \${...}를 풀지 못했습니다. 가리키는 이름이 있는지 sudo ade edit로 확인합니다."
            // 주소나 이름, 비밀번호가 틀렸거나 DB가 꺼져 있다. 뒤의 둘은 연결을 제때 얻지 못했거나 DB가 연결을 거절했을 때다. 읽는 도중에 끊긴 것은 아래의 일반 문구로 알린다.
            causes.any { it is CannotGetJdbcConnectionException || it is SQLTransientConnectionException || it is SQLNonTransientConnectionException } ->
                "DB에 연결하지 못했습니다. sudo ade check로 원인을 확인합니다."
            // 서버가 켜질 때 table을 만들고 고친다(Flyway). 이 명령은 맞는지만 본다.
            causes.any { it is SchemaManagementException } -> "DB의 table이 이 버전과 맞지 않습니다. 서버를 한 번도 켜지 않았거나 새 버전으로 올린 뒤 아직 켜지 않았을 수 있습니다. sudo ade status와 sudo ade logs로 확인합니다."
            else -> "할 일을 읽지 못했습니다(${causes.last().javaClass.simpleName}). sudo ade check와 sudo ade logs로 확인합니다."
        }
    }

    private fun refuse(reason: String): Int {
        err.println(reason)
        return 1
    }

    private class Found(val counts: InboxCounts, val page: InboxPage)

    companion object {
        private val MORE = "    오래 기다린 것부터 ${Inbox.PAGE_SIZE}개까지 출력했습니다."
        private const val BRIEF_LENGTH = 200
        private val CONTROLS = Regex("[\\p{Cc}\\u2028\\u2029]")

        // 글의 방향을 바꾸거나 폭이 없는 문자(Cf), 앞 글자의 모양만 고르는 문자.
        private val HIDDEN = Regex("[\\p{Cf}\\u034F\\uFE00-\\uFE0F\\x{E0100}-\\x{E01EF}]")

        // 빈칸(Z)과, 글자이지만 빈칸으로 보이는 한글 채움 문자와 점자 빈칸.
        private val BLANKS = Regex("[\\s\\p{Z}\\u115F\\u1160\\u3164\\uFFA0\\u2800]+")

        // 서버의 접속 정보에 덧붙인다. 읽기만 하는 연결이라 이 명령이 무엇을 부르든 DB는 바뀌지 않는다. DB가 응답하지 않을 때 명령이 멈춰 있지 않게 한다.
        // 서버를 살피려고 켜 둔 쿼리 출력은 끈다. 할 일 앞에 쿼리가 섞여 나온다.
        private val CONNECTION: Map<String, Any> = mapOf(
            "spring.jpa.show-sql" to "false",
            "spring.datasource.hikari.read-only" to "true",
            "spring.datasource.hikari.maximum-pool-size" to "2",
            "spring.datasource.hikari.minimum-idle" to "0",
            "spring.datasource.hikari.connection-timeout" to "5000",
            "spring.datasource.hikari.data-source-properties.connectTimeout" to "5000",
            "spring.datasource.hikari.data-source-properties.socketTimeout" to "10000",
        )
    }
}

// 할 일을 읽는 InboxReader와 그것이 기대는 것, 그리고 DB 연결. 서버의 bean을 모두 찾아 만들지 않고 여기에 적은 것만 만든다.
// @Configuration을 붙이지 않는다. 붙이면 서버가 이 class를 찾아 자기 설정으로 읽는다.
@ImportAutoConfiguration(
    DataSourceAutoConfiguration::class, JdbcTemplateAutoConfiguration::class, JdbcClientAutoConfiguration::class, HibernateJpaAutoConfiguration::class,
    TransactionAutoConfiguration::class, JacksonAutoConfiguration::class,
)
@EntityScan(basePackageClasses = [TaskRepository::class])
@EnableJpaRepositories(basePackageClasses = [TaskRepository::class])
@Import(
    InboxReader::class, TaskSummaryReader::class, AutoMergeReader::class, PriorTaskReader::class, IssueTitles::class, AgentReader::class, DatabaseProjectCatalog::class,
    InboxRepository::class, InquiryRepository::class, ProjectWorkRepository::class, ProjectRepository::class, TaskRepository::class, PullRequestRepository::class, TaskFixRepository::class,
    TaskBoardRepository::class, TurnRepository::class, AutoMergeRepository::class, AgentRepository::class, IssueTitleRepository::class, IssueAssignmentRepository::class,
)
internal class InboxBeans
