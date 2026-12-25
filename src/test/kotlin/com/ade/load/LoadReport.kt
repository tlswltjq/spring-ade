package com.ade.load

import com.ade.AdeApplication
import com.ade.FakeAgentRunner
import com.ade.FakeWorkerConfiguration
import com.ade.application.GetResources
import com.ade.application.RegisterAgent
import com.ade.application.ReportRunState
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentUsage
import com.ade.testAgent
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.measureTime
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.mysql.MySQLContainer

// 가짜 agent로 부하를 걸고, 쌓인 기록과 기다리는 작업의 수에 따라 서버가 얼마나 느려지는지 표로 출력한다.
//   ./gradlew loadReport                          정해 둔 크기를 모두 잰다
//   ./gradlew loadReport -Psizes=20000x1000       끝난 시도 20,000개, 기다리는 작업 1,000개만 잰다
// 서버의 코드와 MySQL은 진짜다. agent, git, GitHub, 검증은 가짜다(FakeWorkerConfiguration).
fun main(args: Array<String>) {
    val sizes: List<LoadSize> = args.firstOrNull()?.split(",")?.map { size -> size.split("x").let { LoadSize(it[0].toInt(), it[1].toInt()) } } ?: LoadSize.DEFAULTS
    MySQLContainer("mysql:8.4").use { mysql ->
        mysql.start()
        // 첫 회차는 JVM이 덜 데워져 느리다. 버린다.
        LoadRun(mysql, LoadSize(history = 100, queue = 200)).run()
        println("작업 ${LoadRun.WORKERS}개를 함께 실행한다. agent는 ${LoadRun.AGENT_TIME.toMillis()}ms 만에 끝난다. 시간은 중앙값 / p95 / 최대(ms)다.")
        println()
        println("| 끝난 시도 | 기다리는 작업 | 꺼내기 | 꺼낼 것이 없을 때 | 접수 | 조회 | 현황 화면 | 자원 조회 | 지표 읽기 | 끝낸 작업(1초) | HTTP 오류 |")
        println("|---|---|---|---|---|---|---|---|---|---|---|")
        val results: List<LoadResult> = sizes.map { size -> LoadRun(mysql, size).run().also { println(it.row()) } }
        results.forEach {
            println("\n### 끝난 시도 ${it.size.history}개, 기다리는 작업 ${it.size.queue}개에서 DB가 가장 오래 일한 query\n")
            println("| 모두 더한 시간 | 횟수 | 평균 | query |\n|---|---|---|---|")
            it.statements.forEach(::println)
        }
    }
}

class LoadSize(
    // 끝난 시도의 수. 작업마다 하나다.
    val history: Int,
    val queue: Int,
) {
    companion object {
        // 둘째가 목표로 정한 크기고, 나머지는 어느 쪽이 느리게 하는지 보려고 하나씩 바꾼 것이다(#62).
        val DEFAULTS: List<LoadSize> = listOf(LoadSize(1_000, 1_000), LoadSize(20_000, 1_000), LoadSize(100_000, 1_000), LoadSize(20_000, 5_000), LoadSize(100_000, 5_000))
    }
}

class LoadResult(
    val size: LoadSize,
    private val timings: List<Timings>,
    private val finishedPerSecond: Double,
    private val errors: Int,
    // DB에서 가장 오래 걸린 것부터.
    val statements: List<String>,
) {
    fun row(): String = "| ${"%,d".format(size.history)} | ${"%,d".format(size.queue)} | ${timings.joinToString(" | ")} | ${"%.1f".format(finishedPerSecond)} | $errors |"
}

class LoadRun(
    private val mysql: MySQLContainer,
    private val size: LoadSize,
) {
    private val jdbcClient: JdbcClient = connect("test")
    private val http: HttpClient = HttpClient.newHttpClient()

    fun run(): LoadResult {
        // table을 만들고 에이전트를 등록한다. 자료를 넣는 동안에는 worker를 켜지 않는다.
        start(worker = false).use {
            it.getBean(RegisterAgent::class.java).apply {
                execute(testAgent(name = "subscription", resource = SUBSCRIPTION))
                execute(testAgent(name = "api", resource = API_KEY, budgetUsd = BigDecimal.ONE))
            }
            DriverManager.getConnection(mysql.jdbcUrl, "test", mysql.password).use { connection -> LoadData(connection).insert(size) }
        }
        return start(worker = true).use { measure(it) }
    }

    private fun measure(context: ConfigurableApplicationContext): LoadResult {
        val search: SearchTimes = context.getBean(SearchTimes::class.java)
        context.getBean(FakeAgentRunner::class.java).behavior = {
            Thread.sleep(AGENT_TIME)
            AgentResult(AgentOutcome.SUCCEEDED, usage = AgentUsage(emptyList(), complete = true))
        }
        val port: String = checkNotNull(context.environment.getProperty("local.server.port"))
        val ids: List<String> = jdbcClient.sql("select id from task where status = 'QUEUED' order by created_at desc limit 200").query(String::class.java).list().filterNotNull()
        // 앞의 몇 초는 연결과 cache가 준비되는 동안이라 재지 않는다.
        Thread.sleep(3_000)
        search.clear()
        connect("root").sql("truncate table performance_schema.events_statements_summary_by_digest").update()
        val finishedBefore: Int = countFinished()

        val submit = Timings()
        val read = Timings()
        val board = Timings()
        val resources = Timings()
        val report = Timings()
        var errors = 0
        val measured: kotlin.time.Duration = measureTime {
            // 느릴수록 적게 보낸다. 수를 정해 두면 느린 크기에서 끝나지 않는다.
            val start: TimeMark = TimeSource.Monotonic.markNow()
            generateSequence(0) { it + 1 }.takeWhile { start.elapsedNow() < MEASURE_TIME }.forEach { index ->
                val body = """{"repo":"octo/sample","issue":${1_000_000 + index},"agent":"api","instruction":"고친다"}"""
                val submitted = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/tasks")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
                if (submit.time { send(submitted) } != 201) errors++
                if (read.time { send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/tasks/${ids[index % ids.size]}"))) } != 200) errors++
                if (index % 10 == 0) {
                    if (board.time { send(HttpRequest.newBuilder(URI("http://127.0.0.1:$port/ui/tasks"))) } != 200) errors++
                    resources.time { context.getBean(GetResources::class.java).execute() }
                    report.time { context.getBean(ReportRunState::class.java).execute() }
                }
                Thread.sleep(REQUEST_INTERVAL)
            }
        }
        val finished: Double = (countFinished() - finishedBefore) / (measured.inWholeMilliseconds / 1000.0)
        val statements: List<String> = findSlowStatements()
        val found: Timings = search.found()

        // 남은 작업이 모두 바쁜 구독을 기다리게 한다. worker 열 가운데 아홉이 꺼낼 것을 찾지 못하고 되풀이한다.
        waitForSubscription()
        Thread.sleep(1_000)
        search.clear()
        Thread.sleep(5_000)
        return LoadResult(size, listOf(found, search.notFound(), submit, read, board, resources, report), finished, errors, statements)
    }

    // 한꺼번에 바꾸면 worker의 트랜잭션과 서로 잠가 deadlock이 난다. 하나씩 바꾼다.
    private fun waitForSubscription() = DriverManager.getConnection(mysql.jdbcUrl, "test", mysql.password).use { connection ->
        val ids: List<String> = jdbcClient.sql("select id from task where status = 'QUEUED' and agent_name = 'api'").query(String::class.java).list().filterNotNull()
        connection.prepareStatement("update task set agent_name = 'subscription' where id = ? and status = 'QUEUED'").use { statement ->
            ids.forEach {
                statement.setString(1, it)
                statement.executeUpdate()
            }
        }
    }

    private fun send(request: HttpRequest.Builder): Int = http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode()

    private fun countFinished(): Int = jdbcClient.sql("select count(*) from task where status = 'PR_OPENED'").query(Int::class.java).single()

    private fun findSlowStatements(): List<String> = connect("root").sql(
        """
        select concat('| ', round(sum_timer_wait / 1e9), 'ms | ', count_star, ' | ', round(avg_timer_wait / 1e9, 1), 'ms | `', left(replace(digest_text, '`', ''), 230), '` |')
          from performance_schema.events_statements_summary_by_digest where schema_name = 'test' order by sum_timer_wait desc limit 6
        """,
    ).query(String::class.java).list().filterNotNull()

    private fun connect(user: String): JdbcClient =
        JdbcClient.create(DriverManagerDataSource(mysql.jdbcUrl, user, mysql.password))

    private fun start(worker: Boolean): ConfigurableApplicationContext =
        SpringApplicationBuilder(AdeApplication::class.java, FakeWorkerConfiguration::class.java, SearchTimesConfiguration::class.java).run(
            "--server.port=0", "--logging.level.root=warn", "--spring.main.banner-mode=off", "--spring.datasource.url=${mysql.jdbcUrl}",
            "--spring.datasource.username=${mysql.username}", "--spring.datasource.password=${mysql.password}",
            "--ade.worker.enabled=$worker", "--ade.worker.concurrency=$WORKERS", "--ade.worker.interval=100ms",
            // 목록의 한 자리만 바꿀 수 없어 모두 적는다.
            "--ade.resources[0].name=$SUBSCRIPTION", "--ade.resources[0].type=claude-subscription", "--ade.resources[0].credential=unused-subscription",
            "--ade.resources[1].name=$API_KEY", "--ade.resources[1].type=anthropic-api-key", "--ade.resources[1].credential=unused-key",
            "--ade.resources[1].concurrency=$WORKERS", "--ade.resources[1].budget-usd=10000000",
        )

    companion object {
        const val WORKERS = 10
        const val SUBSCRIPTION = "claude-main"
        const val API_KEY = "anthropic-key"
        val AGENT_TIME: Duration = Duration.ofMillis(500)
        private val MEASURE_TIME: kotlin.time.Duration = 15.seconds
        private val REQUEST_INTERVAL: Duration = Duration.ofMillis(40)
    }
}
