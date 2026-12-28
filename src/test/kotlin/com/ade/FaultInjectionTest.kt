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

    // 질문의 번호마다 보낸 답. 서버가 받을 수 있는 것만 적는다.
    private val answers: MutableMap<Long, MutableSet<String>> = mutableMapOf()

    // 사람이 다시 맡긴 작업. 물을 수 있는 횟수를 새로 센다.
    private val retried: MutableSet<String> = mutableSetOf()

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
        // 답인지는 쓴 때로도 가린다.
        gitHub.datesPullRequestComments = true
        real.anthropic.behavior = { request -> FakeAnthropic.message("tool_use", if (request["messages"].size() == 1) listOf(READ, READ_ISSUE).random() else SUBMIT) }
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
            checkAsked()
            Thread.sleep(Random.nextLong(700))
        }
        injector.join()
        println("일으킨 장애: $faults")
        try {
            // 끊긴 것을 1분마다 정리하고, 그 뒤에 다시 실행한다. 다 끝난 것 같아도 방금 연 PR의 CI를 보고 고치기 시작할 수 있다.
            var quietSince: Instant? = null
            val settled: MutableSet<Long> = mutableSetOf()
            real.waitUntil(Duration.ofMinutes(5), "끝나지 않았다") {
                checkAsked()
                // 남은 질문에 모두 답한다. 답하지 않으면 작업은 끝없이 기다린다.
                findOpen().filter { it.id !in settled }.forEach { question ->
                    settled += question.id
                    if (question.id % 2 == 0L) sendAnswer(question, "1") else answerByComment(question, "Q${question.id} 2")
                }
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
        // 답을 기다리는 작업을 한 번은 취소해, 거둔 질문에도 그렇다고 남기는지 본다.
        if (real.rows("select id from inquiry where status = 'WITHDRAWN' limit 1").isEmpty()) {
            real.rows("select id from task where status = 'ASKED' limit 1").singleOrNull()?.let { send("/tasks/${it.single()}/cancel") }
        }
        val open: List<Int> = gitHub.pullRequests.indices.map { it + 1 }.filter { it !in ended }
        when (random.nextInt(20)) {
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
            10 -> real.rows("select id from task where status in ('RUNNING', 'QUEUED', 'ASKED')").randomOrNull(random)?.let { send("/tasks/${it.single()}/cancel") }
            11 -> real.rows("select id from task where status in ('FAILED', 'CANCELED')").randomOrNull(random)?.let {
                retried += it.single()
                send("/tasks/${it.single()}/retry")
            }
            // 앞의 작업은 끝나지 않았거나, 멈췄거나, 이미 병합됐을 수 있다.
            12, 13 -> commented.randomOrNull(random)?.let { if (real.rows("select id from task where active = 1").size < 12) comment(++issues, KINDS.random(random), "/ade #$it 뒤에") }
            14, 15, 16, 17 -> findOpen().randomOrNull(random)?.let { answer(it) }
            // 이미 닫힌 질문에도 답한다.
            18 -> findAsked("").randomOrNull(random)?.let { answer(it) }
            // 답을 기다리는 곳에 답이 아닌 것을 시키거나, 답할 질문이 없는 곳에 답한다.
            19 -> if (random.nextBoolean()) findOpen().randomOrNull(random)?.let { gitHub.comment(it.number, "/ade Q${it.id} 9") } else commented.randomOrNull(random)?.let { gitHub.comment(it, "/ade Q999999 1") }
        }
    }

    // 서버가 사람에게 물은 것. number는 그것을 단 이슈나 PR의 번호다.
    private class Question(val id: Long, val number: Int)

    private fun findOpen(): List<Question> = findAsked("where status = 'OPEN'")

    private fun findAsked(condition: String): List<Question> = real.rows("select concat_ws('|', id, issue_number) from inquiry $condition").map { (id, number) -> Question(id.toLong(), number.toInt()) }

    // 댓글과 API로, 하나로 또는 서로 다른 답을 함께 보낸다. 먼저 닿은 것 하나만 받아야 한다.
    private fun answer(question: Question) = when (random.nextInt(7)) {
        0 -> answerByComment(question, "Q${question.id} 1")
        1 -> answerByComment(question, "2")
        2 -> answerByComment(question, "Q${question.id} 가운데로 한다 ${random.nextInt(1_000_000)}")
        3 -> sendAnswer(question, "1")
        4 -> sendAnswer(question, "위로 한다 ${random.nextInt(1_000_000)}")
        5 -> repeat(3) { sendAnswer(question, "${it % 2 + 1}") }
        else -> {
            answerByComment(question, "Q${question.id} 1")
            answerByComment(question, "Q${question.id} 1")
            sendAnswer(question, "2")
        }
    }

    // 번호를 적지 않은 답은 그사이 물은 다른 질문의 답이 될 수 있다.
    private fun answerByComment(question: Question, text: String) {
        val expected: String = OPTIONS[text.substringAfter(' ')] ?: text.substringAfter(' ')
        (if (text.startsWith("Q")) listOf(question) else findAsked("where issue_number = ${question.number}")).forEach { answers.getOrPut(it.id) { mutableSetOf() } += expected }
        gitHub.comment(question.number, "/ade $text")
    }

    private fun sendAnswer(question: Question, text: String) {
        answers.getOrPut(question.id) { mutableSetOf() } += OPTIONS[text] ?: text
        send("/inquiries/${question.id}/answer", if (text in OPTIONS) """{"option":$text}""" else """{"text":"$text"}""")
    }

    // 답을 기다리는 작업에는 열린 질문이 하나 있고, 열린 질문의 작업은 답을 기다린다. 한 번에 읽어 한 때의 값을 본다.
    private fun checkAsked() = assertEquals(
        emptyList<Any>(),
        real.rows(
            "select concat_ws(' ', t.id, t.status, count(q.id)) from task t left join inquiry q on q.subject_id = t.id and q.status = 'OPEN' group by t.id, t.status having count(q.id) <> if(t.status = 'ASKED', 1, 0)",
        ),
    )

    private fun send(path: String, body: String = "") = Thread.ofVirtual().start {
        try {
            val status: Int = real.post(path, body).statusCode()
            if (status !in setOf(200, 201, 202, 409, 500, 503)) println("$path $status")
        } catch (e: IOException) {
            // 서버가 꺼져 있다.
        }
    }

    private fun comment(issue: Int, kind: String, text: String = "/ade") {
        commented += issue
        if (kind == BREAKS || kind == ASKS) broken += issue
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
            gitHub.comments[pr].orEmpty().withIndex().filter { it.value.startsWith("/ade") && !ANSWER.containsMatchIn(it.value) }.map { "${FakeGitHub.PR_URL}/$pr#issuecomment-${it.index}" }
        }.filter { it !in done }
        // PR의 질문에 쓴 답.
        val unread: List<String> = gitHub.comments.keys.filter { it <= gitHub.pullRequests.size }.flatMap { pr ->
            gitHub.comments[pr].orEmpty().withIndex().filter { ANSWER.containsMatchIn(it.value) }.map { "${FakeGitHub.PR_URL}/$pr#issuecomment-${it.index}" }
        }.filter { it !in requested }
        return missed.map { "접수 안 됨 $it" } + unasked.map { "PR 댓글 안 봄 $it" } + unread.map { "PR의 답 안 봄 $it" } +
            // 앞의 작업이 멈췄거나 PR이 열려 있으면 계속 기다리는 것이 맞다.
            real.rows("select concat(t.id, ' ', t.status) from task t where t.active = 1 and not (t.status = 'QUEUED' and $BLOCKED)").map { "작업 ${it.single()}" } +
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
        count("질문", "select concat(status, if(issue_number > 10000, ' 이슈', ' PR'), if(answered_by is null, '', ' 댓글로')) from inquiry")
        count("고치기", "select concat(kind, ' ', ifnull(result, '-')) from task_fix")
    }

    private fun count(name: String, sql: String) = real.jdbcClient.sql(sql).query(String::class.java).list().filterNotNull().groupingBy { it }.eachCount()
        .forEach { (value, count) -> println("  $name $count: ${value.replace("\n", " ")}") }

    private fun verify() {
        // 가짜 agent가 일부러 실패한 것뿐이다. 장애 때문에 끝난 것은 없다.
        // 실패한 뒤에 다시 맡긴 것도 보게 시도까지 본다.
        val failures: List<String> = real.rows("select failure_reason from task where status = 'FAILED' union all select failure_reason from task_attempt where status = 'FAILED'").map { it.first() }
        assertEquals(emptyList<String>(), failures.filterNot { reason -> AGENT_FAILURES.any { it in reason } })
        // 분석은 서버를 강제로 끝냈거나, 꺼낸 것을 저장하고 답을 받지 못했을 때만 끊긴다.
        assertEquals(emptyList<Any>(), real.rows("select failure_reason from analysis where status = 'FAILED'"))
        assertTrue(real.rows("select id from analysis where status = 'INTERRUPTED'").size <= listOf("서버 강제 종료", "DB 끊김", "DB 순간 끊김", "DB 답 잃음").sumOf { faults[it] ?: 0 })
        // 검증에 실패한 것은 이어서 고치느라 다시 실행한다.
        assertEquals(emptyList<Any>(), real.rows("select concat_ws('|', task_id, fix_number) from task_attempt where status = 'SUCCEEDED' and check_failure is null and not rejected group by task_id, fix_number having count(*) > 1"))

        verifyQuestions()

        // 맞게 고친 것은 검증이 실패하지 않는다.
        val failedChecks: Set<Int> = real.rows("select distinct t.issue_number from task t join task_attempt a on a.task_id = t.id where a.check_failure is not null").map { it.single().toInt() }.toSet()
        assertEquals(emptySet<Int>(), failedChecks - broken)

        // 앞의 작업이 끝나기 전에 시작한 것은 없다. 앞의 PR을 나중에 병합했을 수도 있어 때도 견준다.
        assertEquals(emptyList<Any>(), real.rows("select t.id from task t where $BLOCKED and exists (select 1 from task_attempt a where a.task_id = t.id)"))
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

    // 물은 것은 모두 사람에게 닿았고, 받은 답은 다음 agent에 그대로 갔다.
    private fun verifyQuestions() {
        val attempts: List<Attempt> = real.rows(
            "select concat_ws('|', a.id, a.task_id, a.fix_number, a.attempt_number, a.rejected, ifnull(a.failure_reason, '-'), t.status, t.fix_number, ifnull(f.result, '-'), replace(a.final_response, '\n', ' ')," +
                " (select count(*) from inquiry q where q.attempt_id = a.id), (select count(*) from inquiry q where q.subject_id = a.task_id and q.status = 'ANSWERED' and q.closed_at <= a.started_at))" +
                " from task_attempt a join task t on t.id = a.task_id left join task_fix f on f.task_id = a.task_id and f.fix_number = a.fix_number" +
                " where a.status = 'SUCCEEDED' and a.final_response like '처음 %' order by a.task_id, a.attempt_number",
        ).map { Attempt(it) }
        for (attempt: Attempt in attempts) {
            assertEquals(attempt.answered, attempt.told) { "$attempt: agent가 받은 답의 수가 다르다" }
            // 묻지 않은 것은 질문이 없고, 물은 것은 질문이 하나 있거나, 횟수를 다 썼거나, 묻기 전에 취소했다.
            val refused: Boolean = attempt.reason.startsWith("사람에게 물을 수 있는 횟수")
            when {
                !attempt.asks -> assertEquals(0, attempt.inquiries, "$attempt")
                attempt.inquiries == 1 -> assertTrue(attempt.isRejected && attempt.reason.startsWith("사람에게 물었습니다(Q"), "$attempt")
                refused -> assertTrue(attempt.isRejected && attempt.inquiries == 0, "$attempt")
                else -> assertTrue(attempt.inquiries == 0 && attempt.isCanceled) { "$attempt: 물은 것을 잃었다" }
            }
        }
        // 묻고 멈춘 바로 다음의 시도는 고치던 것을 이어받는다.
        attempts.zipWithNext().filter { (asked, next) -> asked.asks && asked.isRejected && next.taskId == asked.taskId && next.fix == asked.fix && next.number == asked.number + 1 }
            .forEach { (asked, next) -> assertEquals(asked.linesAfter, next.linesBefore) { "$asked -> $next: 고치던 것을 잃었다" } }
        // 다시 맡기지 않았으면 맡은 일 하나에서 세 번까지다.
        real.rows("select concat_ws('|', a.task_id, a.fix_number, count(*)) from inquiry q join task_attempt a on a.id = q.attempt_id group by a.task_id, a.fix_number")
            .filter { it[0] !in retried }.forEach { assertTrue(it[2].toInt() <= 3, "$it") }

        val posted: List<String> = gitHub.comments.values.flatten().filter { it.startsWith("<!-- ade:") }
        for ((id: String, status: String, answer: String) in real.rows("select concat_ws('|', id, status, ifnull(answer, '-')) from inquiry")) {
            assertEquals(1, posted.count { "**Q$id. 답이 필요하다.**" in it }, "Q$id 질문")
            assertEquals(if (status == "ANSWERED") 1 else 0, posted.count { "\nQ${id}의 답을 받았다." in it }, "Q$id 답")
            assertEquals(if (status == "WITHDRAWN") 1 else 0, posted.count { "\nQ${id}에는 답하지 않아도 된다." in it }, "Q$id 거둠")
            if (status == "ANSWERED") assertTrue(answer in answers[id.toLong()].orEmpty()) { "Q$id: 보낸 답 ${answers[id.toLong()]}, 받은 답 $answer" }
        }
    }

    // asks-sometimes가 끝낸 시도. 응답은 "처음 1 나중 2 답 1"로 시작한다. 앞의 둘은 묻기 전에 고친 줄의 수고, 뒤는 prompt에 든 답의 수다.
    private class Attempt(private val row: List<String>) {
        val taskId: String = row[1]
        val fix: Int = row[2].toInt()
        val number: Int = row[3].toInt()
        val isRejected: Boolean = row[4] == "1"
        val reason: String = row[5]
        val isCanceled: Boolean = if (row[7].toInt() == fix) row[6] == "CANCELED" else row[8] == "CANCELED"
        private val response: List<String> = row[9].split(" ")
        val linesBefore: Int = response[1].toInt()
        val linesAfter: Int = response[3].toInt()
        val told: Int = response[5].toInt()
        val asks: Boolean = "ade-question" in row[9]
        val inquiries: Int = row[10].toInt()
        val answered: Int = row[11].toInt()

        override fun toString(): String = row.joinToString("|")
    }

    companion object {
        private val FAULTS: List<String> = listOf(
            "DB 끊김", "DB 순간 끊김", "DB 답 잃음", "DB 멈춤", "GitHub 502", "GitHub 가끔 502", "GitHub 한도", "GitHub 느림", "GitHub 끊음", "GitHub 이상한 답", "GitHub 답 잃음",
            "git 502", "git 느림", "git 끊음", "git 답 잃음", "서버 강제 종료",
        )

        // 가짜 claude가 할 일(fake-claude/claude).
        private const val BREAKS = "breaks-sometimes"
        private const val ASKS = "asks-sometimes"
        private val KINDS: List<String> = listOf("works", "works", "success", "limits-sometimes", "no-changes", "error", "dies", BREAKS, BREAKS, ASKS, ASKS, ASKS, ASKS)

        // 답으로 읽는 글.
        private val ANSWER = Regex("^/ade (Q[0-9]+ |[0-9]+$)")

        // asks-sometimes가 묻는 것의 선택지.
        private val OPTIONS: Map<String, String> = mapOf("1" to "왼쪽", "2" to "오른쪽")
        private val AGENT_FAILURES: List<String> = listOf("사람에게 물을 수 있는 횟수(3번)를 다 썼는데", "에이전트가 결과를 남기지 않고 끝났습니다.", "무언가 잘못됐다", "검증에 실패했습니다.")

        // t가 기다리는 작업과 그 PR. 서버의 TaskSql과 따로 적어, 거기가 틀려도 찾는다.
        private const val PRIOR = "left join task_prior link on link.task_id = t.id left join task prior on prior.id = link.prior_id left join pull_request pr on pr.task_id = link.prior_id"
        private const val PRIOR_ENDED = "ifnull((prior.status = 'NO_CHANGES' and ifnull(prior.no_change_result, 'CONFIRMED') in ('CONFIRMED', 'UNCHECKED', 'ACCEPTED')) or pr.state = 'MERGED', false)"
        private const val BLOCKED = "exists (select 1 from task_prior link left join task prior on prior.id = link.prior_id left join pull_request pr on pr.task_id = link.prior_id where link.task_id = t.id and not $PRIOR_ENDED)"

        private val READ: Map<String, Any> = FakeAnthropic.toolUse("t1", "read_file", mapOf("path" to "README.md"))

        // 처음 맡긴 이슈. 서버의 답이 달려 있어 DB와도 견준다.
        private val READ_ISSUE: Map<String, Any> = FakeAnthropic.toolUse("t1", "read_issue", mapOf("number" to 10_001))
        private val SUBMIT: Map<String, Any> = FakeAnthropic.toolUse(
            "t2", "submit_plan",
            mapOf(
                "summary" to "나눈다", "questions" to emptyList<Any>(),
                "proposals" to listOf("a", "b").map { mapOf("scope" to it, "instruction" to "고친다", "reason" to "작다", "evidence_files" to listOf("README.md")) },
            ),
        )
    }
}
