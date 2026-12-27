package com.ade

import com.ade.storage.FakeAnthropic
import com.ade.storage.FakeGitHub
import com.sun.net.httpserver.HttpExchange
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir

// 진짜 서버를 켜 두고, 사람이 하듯 이슈와 PR에 댓글을 쓰고 commit을 더하고 취소하고 다시 맡기는 동안, 서버 밖의 장애를 임의로 일으킨다.
// 서버를 강제로 끝내는 것만 되풀이하는 CrashRecoveryTest와 달리, 켜 둔 채로 DB와 GitHub가 끊기거나 답을 잃는다.
@Tag("fault")
class FaultInjectionTest(
    @param:TempDir(cleanup = CleanupMode.ON_SUCCESS) private val root: Path,
) {
    private val seconds: Long = System.getProperty("ade.fault.seconds").toLong()
    // 장애의 순서와 길이. 사람이 하는 일과 겹치는 때는 실행마다 다르다.
    private val faultRandom = Random(System.getProperty("ade.fault.seed").toLong())
    private val random = Random(System.getProperty("ade.fault.seed").toLong())
    private val real = RealServer(root)
    private val gitHub: FakeGitHub = real.gitHub
    private val database = FaultyPort(real.databasePort)
    private val gitServer = GitHttpServer(real.origin.parent.parent)

    // PR의 번호와 겹치지 않게 한다. 가짜 GitHub는 이슈와 PR의 댓글을 구분하지 않는다.
    private var issues = 10_000
    private val faults: MutableMap<String, Int> = sortedMapOf()

    // 댓글로 맡긴 이슈의 번호.
    private val commented: MutableSet<Int> = mutableSetOf()

    // 병합하거나 닫은 PR의 번호.
    private val ended: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    // 병합한 PR의 번호와 그때.
    private val merged: MutableMap<Int, Instant> = mutableMapOf()

    // agent가 일부러 틀리게 고치는 이슈의 번호.
    private val broken: MutableSet<Int> = mutableSetOf()

    // 댓글로 시킨 PR의 번호와 그 횟수.
    private val requests: MutableMap<Int, Int> = mutableMapOf()

    @AfterEach
    fun cleanUp() {
        database.close()
        gitServer.close()
        real.close()
    }

    @Test
    @DisplayName("DB와 GitHub가 끊기고 서버가 멈추기를 되풀이해도, 그 때문에 실패하는 작업이 없고, agent를 두 번 실행하지 않고, 시킨 것을 모두 한 번씩만 한다")
    fun settles() {
        // 작업의 branch만 push한다. 기준 branch를 checkout한 저장소여도 된다.
        real.git.run(real.origin, "config", "http.receivepack", "true")
        gitHub.headOf = { real.git.run(real.origin, "rev-parse", it).trim() }
        gitHub.ciLog = "##[error]Process completed with exit code 1."
        gitHub.ciOf = { commit ->
            // agent가 한 번 고친 commit은 CI가 실패하고, 두 번 고친 commit은 통과한다.
            if (real.git.run(real.origin, "show", "$commit:fake-claude.txt").trim().lines().size == 1) "failure" else "success"
        }
        real.anthropic.behavior = { request -> FakeAnthropic.message("tool_use", if (request["messages"].size() == 1) READ else SUBMIT) }
        start()
        real.waitUntilUp()
        real.registerAgent("crash", """{"model":"some-model","resources":["crash"]}""")
        real.registerAgent("analyst", """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["crash"],"budgetUsd":1}""")
        real.waitUntil(Duration.ofSeconds(10), "저장소를 보지 않았다") { real.rows("select repo from issue_watch").size == 1 }

        val deadline: Instant = Instant.now().plusSeconds(seconds)
        val injector: Thread = Thread.ofPlatform().start {
            while (Instant.now().isBefore(deadline)) {
                Thread.sleep(faultRandom.nextLong(3000))
                inject()
            }
            heal()
        }
        while (Instant.now().isBefore(deadline)) {
            act()
            Thread.sleep(Random.nextLong(700))
        }
        injector.join()
        println("일으킨 장애: $faults")
        try {
            // 끊긴 것을 1분마다 정리하고, 그 뒤에 다시 실행한다. 다 끝난 것 같아도 방금 연 PR의 CI를 보고 고치기 시작할 수 있다.
            var quietSince: Instant? = null
            real.waitUntil(Duration.ofMinutes(5), "끝나지 않았다") {
                quietSince = if (unsettled().isEmpty()) quietSince ?: Instant.now() else null
                quietSince?.isBefore(Instant.now().minusSeconds(5)) == true
            }
        } finally {
            report()
        }
        verify()
    }

    private fun start() = real.start(
        mapOf(
            "spring.datasource.url" to "jdbc:mysql://127.0.0.1:${database.port}/test",
            "ade.github.git-url" to gitServer.url,
            "ade.default-analyst" to "analyst",
        ),
    )

    private fun inject() {
        val fault: String = FAULTS.random(faultRandom)
        faults.merge(fault, 1, Int::plus)
        val lasts: Long = 100 + faultRandom.nextLong(4000)
        when (fault) {
            "DB 끊김" -> database.mode = FaultyPort.Mode.REFUSE
            "DB 순간 끊김" -> database.cut()
            "DB 답 잃음" -> database.mode = FaultyPort.Mode.LOSE_ANSWER
            "DB 멈춤" -> database.mode = FaultyPort.Mode.STALL
            "GitHub 502" -> gitHub.intercept = { answer(it, 502) }
            "GitHub 한도" -> gitHub.intercept = {
                it.responseHeaders.add("Retry-After", "1")
                answer(it, 403)
            }
            "GitHub 가끔 502" -> gitHub.intercept = { if (Random.nextInt(3) == 0) answer(it, 502) else true }
            "GitHub 느림" -> gitHub.intercept = { Thread.sleep(Random.nextLong(3000)); true }
            "GitHub 끊음" -> gitHub.intercept = { it.close(); false }
            "GitHub 이상한 답" -> gitHub.intercept = { answer(it, 200, "<html>unicorn</html>") }
            "GitHub 답 잃음" -> {
                gitHub.afterOpen = { false }
                gitHub.afterComment = { false }
            }
            "git 502" -> gitServer.intercept = { answer(it, 502) }
            "git 느림" -> gitServer.intercept = { Thread.sleep(Random.nextLong(2000)); true }
            "git 끊음" -> gitServer.intercept = { false }
            "git 답 잃음" -> gitServer.afterHandle = { Random.nextBoolean() }
            "서버 강제 종료" -> {
                real.kill(withChildren = faultRandom.nextBoolean())
                start()
                // 뜨는 중에 DB에 닿지 않으면 서버는 뜨지 못하고 끝난다. 다시 켜는 것은 사람이나 systemd의 일이다.
                real.waitUntilUp()
                return
            }
        }
        Thread.sleep(lasts)
        heal()
    }

    private fun heal() {
        database.mode = FaultyPort.Mode.PASS
        gitHub.intercept = { true }
        gitHub.afterOpen = { true }
        gitHub.afterComment = { true }
        gitServer.intercept = { true }
        gitServer.afterHandle = { true }
    }

    private fun answer(exchange: HttpExchange, status: Int, body: String = """{"message":"error"}"""): Boolean {
        exchange.responseHeaders.add("Content-Type", if (body.startsWith("<")) "text/html" else "application/json")
        exchange.sendResponseHeaders(status, body.length.toLong())
        exchange.responseBody.use { it.write(body.toByteArray()) }
        return false
    }

    private fun act() {
        val open: List<Int> = gitHub.pullRequests.indices.map { it + 1 }.filter { it !in ended }
        when (random.nextInt(14)) {
            0, 1, 2, 3 -> if (real.rows("select id from task where active = 1").size < 12) comment(++issues, KINDS.random(random))
            4 -> comment(++issues, "works", "/ade 분석")
            // 같은 이슈에 잇달아 시킨다.
            5 -> commented.randomOrNull(random)?.let { gitHub.comment(it, "/ade") }
            6, 7 -> open.randomOrNull(random)?.let { pr ->
                requests.merge(pr, 1, Int::plus)
                gitHub.comment(pr, "/ade 한 줄 더 고친다 ${requests[pr]}")
            }
            8 -> open.randomOrNull(random)?.let { real.commitAsPerson(branch(it), "person-${random.nextInt(1_000_000)}.txt") }
            9 -> open.randomOrNull(random)?.let {
                ended += it
                val merges: Boolean = random.nextBoolean()
                if (merges) merged[it] = Instant.now()
                gitHub.changes[it] = mapOf((if (merges) "merged_at" else "closed_at") to "2026-01-02T00:00:00Z")
            }
            10 -> real.rows("select id from task where status in ('RUNNING', 'QUEUED')").randomOrNull(random)?.let { send("/tasks/${it.single()}/cancel") }
            11 -> real.rows("select id from task where status in ('FAILED', 'CANCELED')").randomOrNull(random)?.let { send("/tasks/${it.single()}/retry") }
            // 앞의 작업은 끝나지 않았거나, 멈췄거나, 이미 병합됐을 수 있다.
            12, 13 -> commented.randomOrNull(random)?.let { if (real.rows("select id from task where active = 1").size < 12) comment(++issues, KINDS.random(random), "/ade #$it 뒤에") }
        }
    }

    private fun send(path: String) = Thread.ofVirtual().start {
        try {
            val status: Int = real.post(path).statusCode()
            if (status !in setOf(200, 201, 202, 409, 500, 503)) println("$path $status")
        } catch (e: IOException) {
            // 서버가 꺼져 있다.
        }
    }

    private fun comment(issue: Int, kind: String, text: String = "/ade") {
        commented += issue
        if (kind == BREAKS) broken += issue
        gitHub.issues[issue] = "할 일\n\nfake-claude: $kind"
        gitHub.comment(issue, text)
    }

    private fun branch(number: Int): String = gitHub.pullRequests[number - 1]["head"].asString()

    private fun taskOf(number: Int): String = branch(number).removePrefix("ade/task-")

    private fun unsettled(): List<String> {
        val requested: Set<String> = real.rows("select comment_url from issue_request").map { it.single() }.toSet()
        val missed: List<String> = commented.flatMap { issue ->
            gitHub.comments[issue].orEmpty().withIndex().filter { it.value.startsWith("/ade") }.map { "${FakeGitHub.ISSUE_URL}/$issue#issuecomment-${it.index}" }
        }.filter { it !in requested }
        val done: Set<String> = real.rows("select request_remarks from task_fix where kind = 'REVIEW' and ifnull(result, '-') <> 'DROPPED'").flatMap { it.single().lines() }.toSet()
        val unasked: List<String> = requests.keys.filter { it !in ended }.flatMap { pr ->
            gitHub.comments[pr].orEmpty().withIndex().filter { it.value.startsWith("/ade") }.map { "${FakeGitHub.PR_URL}/$pr#issuecomment-${it.index}" }
        }.filter { it !in done }
        return missed.map { "접수 안 됨 $it" } + unasked.map { "PR 댓글 안 봄 $it" } +
            // 앞의 작업이 멈췄거나 PR이 열려 있으면 계속 기다리는 것이 맞다.
            real.rows("select concat(t.id, ' ', t.status) from task t $PRIOR where t.active = 1 and not (t.status = 'QUEUED' and t.after_task_id is not null and not $PRIOR_ENDED)").map { "작업 ${it.single()}" } +
            real.rows("select concat(id, ' ', status) from analysis where active = 1").map { "분석 ${it.single()}" } +
            real.rows("select id from reply where sent_at is null").map { "답 ${it.single()}" } +
            real.rows("select id from task_attempt where status = 'RUNNING'").map { "시도 ${it.single()}" } +
            real.rows("select task_id from pull_request p where state = 'OPEN' and pr_number in (${(ended + 0).joinToString()})").map { "끝난 PR ${it.single()}" }
    }

    private fun report() {
        println("이슈 ${commented.size}개, PR ${gitHub.pullRequests.size}개, 시도 ${real.rows("select id from task_attempt").size}개")
        count("작업", "select concat(status, if(fix_number > 0, ' 고치기 ', ' '), ifnull(left(failure_reason, 80), '-')) from task")
        count("시도", "select concat(status, ' ', ifnull(left(failure_reason, 80), '-')) from task_attempt")
        count("분석", "select concat(status, ' ', ifnull(left(failure_reason, 80), '-')) from analysis")
        count("기다리는 앞의 작업", "select concat(prior.status, ' ', ifnull(pr.state, '-')) from task t $PRIOR where t.status = 'QUEUED'")
        count("고치기", "select concat(kind, ' ', ifnull(result, '-')) from task_fix")
    }

    private fun count(name: String, sql: String) = real.jdbcClient.sql(sql).query(String::class.java).list().filterNotNull().groupingBy { it }.eachCount()
        .forEach { (value, count) -> println("  $name $count: ${value.replace("\n", " ")}") }

    private fun verify() {
        // 가짜 agent가 일부러 실패한 것뿐이다. 장애 때문에 끝난 것은 없다.
        val failures: List<String> = real.rows("select failure_reason from task where status = 'FAILED'").map { it.first() }
        assertEquals(emptyList<String>(), failures.filterNot { reason -> AGENT_FAILURES.any { it in reason } })
        // 분석은 서버를 강제로 끝냈거나, 꺼낸 것을 저장하고 답을 받지 못했을 때만 끊긴다.
        assertEquals(emptyList<Any>(), real.rows("select failure_reason from analysis where status = 'FAILED'"))
        assertTrue(real.rows("select id from analysis where status = 'INTERRUPTED'").size <= listOf("서버 강제 종료", "DB 끊김", "DB 순간 끊김", "DB 답 잃음").sumOf { faults[it] ?: 0 })
        // 검증에 실패한 것은 이어서 고치느라 다시 실행한다.
        assertEquals(emptyList<Any>(), real.rows("select concat_ws('|', task_id, fix_number) from task_attempt where status = 'SUCCEEDED' and check_failure is null group by task_id, fix_number having count(*) > 1"))

        // 맞게 고친 것은 검증이 실패하지 않는다.
        val failedChecks: Set<Int> = real.rows("select distinct t.issue_number from task t join task_attempt a on a.task_id = t.id where a.check_failure is not null").map { it.single().toInt() }.toSet()
        assertEquals(emptySet<Int>(), failedChecks - broken)

        // 앞의 작업이 끝나기 전에 시작한 것은 없다. 앞의 PR을 나중에 병합했을 수도 있어 때도 견준다.
        assertEquals(emptyList<Any>(), real.rows("select t.id from task t $PRIOR where t.after_task_id is not null and not $PRIOR_ENDED and exists (select 1 from task_attempt a where a.task_id = t.id)"))
        real.rows("select concat_ws('|', t.id, pr.pr_number, date_format(min(a.started_at), '%Y-%m-%dT%H:%i:%s.%fZ')) from task t $PRIOR join task_attempt a on a.task_id = t.id where pr.pr_number is not null group by t.id, pr.pr_number")
            .forEach { (id, number, startedAt) -> assertTrue(Instant.parse(startedAt) >= merged.getValue(number.toInt())) { "$id: 앞의 PR $number 병합 ${merged[number.toInt()]}, 시작 $startedAt" } }

        assertEquals(gitHub.pullRequests.size, gitHub.pullRequests.map { it["head"].asString() }.distinct().size)
        for (number: Int in gitHub.pullRequests.indices.map { it + 1 }) {
            val pushed: Int = real.rows("select fix_number from task_fix where task_id = '${taskOf(number)}' and result = 'PUSHED'").size
            val commits: Int = real.git.run(real.origin, "rev-list", "--count", "--author=ade@localhost", "develop..${branch(number)}").trim().toInt()
            // push한 것을 저장하지 못해 다시 기다리는 사이에 PR이 끝나거나 취소하면, push한 것을 모르고 끝낼 수 있다.
            val isUnknown: Boolean = number in ended || real.rows("select fix_number from task_fix where task_id = '${taskOf(number)}' and result is null").isNotEmpty()
            assertTrue(commits == pushed + 1 || (isUnknown && commits == pushed + 2)) { "${taskOf(number)}: commit $commits, 고침 $pushed" }
        }
        val posted: List<String> = gitHub.comments.values.flatten().filter { it.startsWith("<!-- ade:") }.map { it.lines().first() }
        assertEquals(real.rows("select id from reply").map { "<!-- ade:${it.single()} -->" }.sorted(), posted.sorted())

        // agent가 끝까지 고친 것은 남긴다(WorkspaceCleaner). 그 뒤에 다른 일을 시켰다가 실행하기 전에 취소했어도 그대로 있다. 다른 것은 상태를 저장한 바로 뒤에 지운다.
        val kept: Set<String> = real.rows(
            "select t.id from task t join task_attempt a on a.task_id = t.id where t.status in ('CANCELED', 'FAILED') and a.status = 'SUCCEEDED' and a.attempt_number = (select max(attempt_number) from task_attempt where task_id = t.id)",
        ).map { it.single() }.toSet()
        fun left(): Set<String> = (real.files("tasks") + real.files("git")).toSet() - kept
        try {
            real.waitUntil(Duration.ofSeconds(10), "container나 작업 공간이 남았다") { real.containers().isEmpty() && left().isEmpty() }
        } finally {
            left().forEach { id ->
                println("남은 작업 공간: ${real.rows("select concat_ws(' ', id, status, fix_number) from task where id = '$id'")}")
                println("  시도: ${real.rows("select concat_ws(' ', attempt_number, fix_number, status, failure_reason) from task_attempt where task_id = '$id' order by attempt_number")}")
            }
        }
    }

    companion object {
        private val FAULTS: List<String> = listOf(
            "DB 끊김", "DB 순간 끊김", "DB 답 잃음", "DB 멈춤", "GitHub 502", "GitHub 가끔 502", "GitHub 한도", "GitHub 느림", "GitHub 끊음", "GitHub 이상한 답", "GitHub 답 잃음",
            "git 502", "git 느림", "git 끊음", "git 답 잃음", "서버 강제 종료",
        )

        // 가짜 claude가 할 일(fake-claude/claude).
        private const val BREAKS = "breaks-sometimes"
        private val KINDS: List<String> = listOf("works", "works", "success", "limits-sometimes", "no-changes", "error", "dies", BREAKS, BREAKS)
        private val AGENT_FAILURES: List<String> = listOf("agent가 결과를 남기지 않고 끝났습니다.", "무언가 잘못됐다", "검증에 실패했습니다.")

        // t가 기다리는 작업과 그 PR. 서버의 TaskSql과 따로 적어, 거기가 틀려도 찾는다.
        private const val PRIOR = "left join task prior on prior.id = t.after_task_id left join pull_request pr on pr.task_id = t.after_task_id"
        private const val PRIOR_ENDED = "ifnull((prior.status = 'NO_CHANGES' and ifnull(prior.no_change_result, 'CONFIRMED') in ('CONFIRMED', 'UNCHECKED', 'ACCEPTED')) or pr.state = 'MERGED', false)"

        private val READ: Map<String, Any> = FakeAnthropic.toolUse("t1", "read_file", mapOf("path" to "README.md"))
        private val SUBMIT: Map<String, Any> = FakeAnthropic.toolUse(
            "t2", "submit_plan",
            mapOf(
                "summary" to "나눈다", "questions" to emptyList<Any>(),
                "proposals" to listOf("a", "b").map { mapOf("scope" to it, "instruction" to "고친다", "reason" to "작다", "evidence_files" to listOf("README.md")) },
            ),
        )
    }
}
