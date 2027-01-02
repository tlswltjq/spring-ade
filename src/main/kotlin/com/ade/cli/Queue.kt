package com.ade.cli

import ch.qos.logback.classic.LoggerContext
import com.ade.ClockConfiguration
import com.ade.api.ui.Times
import com.ade.api.ui.WorkQueuePage
import com.ade.api.ui.readShownPage
import com.ade.domain.AdeMode
import com.ade.domain.Project
import com.ade.domain.WorkQueue
import com.ade.preflight.Settings
import com.ade.storage.ProjectRepository
import com.ade.storage.ProjectWorkRepository
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import java.time.ZoneId
import java.util.Properties
import javax.sql.DataSource
import kotlin.system.exitProcess
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.util.PlaceholderResolutionException
import tools.jackson.databind.json.JsonMapper
import ch.qos.logback.classic.Level as LogLevel

// 서버에 설치한 ade 명령이 실행한다: sudo ade queue [쪽 번호]
// 화면의 작업 대기열(/ui/projects/queue)과 같은 쿼리와 문구를 쓴다. 서버를 거치지 않고 DB를 읽기만 하므로 로그인이 필요 없고, 서버가 꺼져 있어도 조회할 수 있다.
fun main(arguments: Array<String>) {
    // library의 로그에는 설정 파일의 내용이 섞일 수 있다. 화면에는 이 명령이 출력하는 내용만 남긴다.
    (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(Logger.ROOT_LOGGER_NAME).level = LogLevel.OFF
    val settings: Settings = Settings.load(Path.of("").toAbsolutePath())
    exitProcess(QueueCommand(settings, ClockConfiguration().clock(), System.out, System.err).run(arguments.toList()))
}

class QueueCommand(
    private val settings: Settings,
    private val clock: Clock,
    private val out: PrintStream,
    private val err: PrintStream,
) {
    // 종료 코드를 돌려준다. 대기열을 읽었으면 비어 있어도 0이고, 읽지 못했으면 1이다.
    fun run(arguments: List<String>): Int {
        val number: Int = if (arguments.isEmpty()) 1 else arguments.singleOrNull()?.toIntOrNull()?.takeIf { it >= 1 }
            ?: return refuse("쪽 번호는 1 이상의 숫자로 적습니다. 예: sudo ade queue 2")
        if (settings.problem != null) return refuse("${settings.problem.message} sudo ade check로 설정을 확인합니다.")
        if (settings.properties.mode != AdeMode.APP) {
            return refuse("로그인이 없는 서버(ade.mode=local)에는 프로젝트별 작업 대기열이 없습니다. 작업 현황은 sudo ade ui에서 확인합니다.")
        }
        // 화면처럼 없는 쪽을 요청하면 첫 쪽을 보여 준다. 끝을 넘은 쪽에서는 전체 건수도 읽히지 않아, 빈 쪽을 그대로 보이면 일이 하나도 없는 것으로 읽힌다.
        // 어떤 오류든 설명은 출력하지 않는다. 설정에 적은 값이나 쿼리, 접속 주소가 들어 있다.
        val page: WorkQueuePage = try {
            val database: DataSource = connect() ?: return refuse("DB의 주소가 없습니다. sudo ade check로 설정을 확인합니다.")
            readShownPage(number, { it.rows.isEmpty() }) { read(database, it) }
        } catch (e: PlaceholderResolutionException) {
            return refuse("DB 접속 정보에 적은 \${...}를 풀지 못했습니다. 가리키는 이름이 있는지 sudo ade edit로 확인합니다.")
        } catch (e: CannotGetJdbcConnectionException) {
            return refuse("DB에 연결하지 못했습니다. sudo ade check로 원인을 확인합니다.")
        } catch (e: RuntimeException) {
            return refuse("대기열을 읽지 못했습니다(${e.javaClass.simpleName}). 서버를 한 번도 켜지 않았거나 DB가 이 버전과 맞지 않을 수 있습니다. sudo ade check와 sudo ade logs로 확인합니다.")
        }
        print(page, number)
        return 0
    }

    // 서버와 같은 접속 정보. 주소가 없으면 null이다.
    private fun connect(): DataSource? {
        val url: String = settings.environment.getProperty("spring.datasource.url")?.ifBlank { null } ?: return null
        val login = Properties().apply {
            settings.environment.getProperty("spring.datasource.username")?.let { setProperty("user", it) }
            settings.environment.getProperty("spring.datasource.password")?.let { setProperty("password", it) }
            // DB가 응답하지 않을 때 명령이 멈춰 있지 않게 한다.
            setProperty("connectTimeout", "5000")
            setProperty("socketTimeout", "10000")
        }
        return DriverManagerDataSource(url, login)
    }

    // 화면은 로그인한 사람의 작업 공간만 보여 주지만, 여기서는 모든 작업 공간을 읽는다. 이 명령을 실행하는 사람은 이미 DB를 읽을 수 있다.
    private fun read(database: DataSource, index: Int): WorkQueuePage {
        val jdbcClient: JdbcClient = JdbcClient.create(database)
        val projects: List<Project> = ProjectRepository(jdbcClient, JsonMapper()).findAll()
        return WorkQueuePage(ProjectWorkRepository(jdbcClient).readQueue(WorkQueue.projectsOf(projects), index), Times(clock))
    }

    private fun print(page: WorkQueuePage, number: Int) {
        out.println("실행 중 ${page.running}건, 대기 중 ${page.waiting}건")
        if (page.rows.isEmpty()) {
            out.println("대기 중이거나 실행 중인 일이 없습니다.")
            return
        }
        out.println(if (page.number == number) "" else "\n${number}쪽이 없어 첫 쪽을 표시합니다.\n")
        page.rows.forEach { row ->
            out.println(listOfNotNull("${row.status}  ${row.kind}", row.target, row.repo, "${row.created.text} 접수", row.retry?.let { "$it 이후 재시도 가능" }).joinToString(" · "))
        }
        if (page.rows.any { it.retry != null }) out.println("\n재시도 시각은 서버의 시간대(${ZoneId.systemDefault().id}) 기준입니다.")
        if (page.hasNext) out.println("\n다음 쪽은 sudo ade queue ${page.number + 1}로 확인합니다.")
    }

    private fun refuse(reason: String): Int {
        err.println(reason)
        return 1
    }
}
