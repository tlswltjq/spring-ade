package com.ade.storage

import com.ade.domain.CiStatus
import com.ade.domain.FailedJob
import com.ade.domain.ResourceCredentials
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HttpCiRunsTest {
    private val gitHub = FakeGitHub()
    private val ciRuns = HttpCiRuns(testGitHubApi(gitHub.url, FakeGitHub.TOKEN), ResourceCredentials(mapOf("a" to "agent-secret")))
    private var server: HttpServer? = null

    @AfterEach
    fun stop() {
        gitHub.close()
        server?.stop(0)
    }

    @Test
    @DisplayName("모두 끝났을 때만 결과를 정한다. 취소되거나 승인을 기다리는 것은 실패로 보지 않는다")
    fun readsStatus() {
        assertNull(status())
        assertEquals(CiStatus.PASSED, status(run(1, conclusion = "success"), run(2, conclusion = "skipped")))
        assertNull(status(run(1, conclusion = "skipped"), run(2, conclusion = "neutral")), "아무것도 돌지 않았다")
        assertEquals(CiStatus.RUNNING, status(run(1, conclusion = "failure"), run(2, conclusion = null)))
        assertEquals(CiStatus.FAILED, status(run(1, conclusion = "failure"), run(2, conclusion = "cancelled")))
        assertEquals(CiStatus.FAILED, status(run(1, conclusion = "timed_out")))
        assertEquals(CiStatus.FAILED, status(run(1, conclusion = "failure"), run(2, conclusion = null, status = "waiting")))
        assertEquals(CiStatus.STOPPED, status(run(1, conclusion = "success"), run(2, conclusion = null, status = "waiting")))
        listOf("cancelled", "action_required", "startup_failure").forEach { assertEquals(CiStatus.STOPPED, status(run(1, conclusion = it), run(2, conclusion = "success")), it) }
    }

    @Test
    @DisplayName("같은 workflow를 다시 돌렸으면 마지막 것만 보고, push와 pull_request로 따로 돈 것은 둘 다 본다")
    fun readsLatestRun() {
        assertEquals(CiStatus.PASSED, status(run(1, number = 5, conclusion = "success"), run(1, number = 4, conclusion = "failure")))
        assertEquals(CiStatus.FAILED, status(run(1, number = 5, conclusion = "success"), run(1, number = 4, conclusion = "failure", event = "push")))
    }

    @Test
    @DisplayName("같은 commit에서 같은 workflow가 다시 돌아 취소된 앞의 실행은 세지 않는다. 뒤의 것도 취소됐거나 건너뛰었거나, 다른 workflow면 센다")
    fun ignoresReplacedRun() {
        fun canceled(number: Int): String = run(1, number = number, conclusion = "cancelled", event = "push")

        assertEquals(CiStatus.PASSED, status(canceled(4), run(1, number = 5, conclusion = "success")))
        assertEquals(CiStatus.RUNNING, status(canceled(4), run(1, number = 5, conclusion = null)))
        assertEquals(CiStatus.FAILED, status(canceled(4), run(1, number = 5, conclusion = "failure")))
        assertEquals(CiStatus.STOPPED, status(canceled(4), run(1, number = 5, conclusion = "cancelled")))
        assertEquals(CiStatus.STOPPED, status(canceled(6), run(1, number = 5, conclusion = "success")))
        assertEquals(CiStatus.STOPPED, status(canceled(4), run(2, number = 5, conclusion = "success")))
        assertEquals(CiStatus.STOPPED, status(canceled(4), run(1, number = 5, conclusion = "skipped"), run(2, conclusion = "success")))
        assertEquals(CiStatus.STOPPED, status(canceled(4), run(1, number = 5, conclusion = "success", repo = "outsider/sample")))
        // 승인을 기다리거나 시작하지 못한 것은 뒤의 실행이 대신하지 않는다.
        assertEquals(CiStatus.STOPPED, status(run(1, number = 4, conclusion = "action_required", event = "push"), run(1, number = 5, conclusion = "success")))
    }

    @Test
    @DisplayName("취소된 실행은 push와 pull_request끼리만 대신한다. 사람이 손으로 돌렸거나 정해 둔 시각에 돈 것은 하는 일이 다를 수 있다")
    fun replacesOnlyBetweenPushAndPullRequest() {
        fun replaced(canceled: String, later: String): CiStatus? =
            status(run(1, number = 4, conclusion = "cancelled", event = canceled), run(1, number = 5, conclusion = "success", event = later))

        assertEquals(CiStatus.PASSED, replaced("push", "pull_request"))
        assertEquals(CiStatus.PASSED, replaced("pull_request", "push"))
        listOf("workflow_dispatch", "schedule", "pull_request_target", "issue_comment").forEach {
            assertEquals(CiStatus.STOPPED, replaced("pull_request", it), it)
            assertEquals(CiStatus.STOPPED, replaced(it, "pull_request"), it)
        }
    }

    @Test
    @DisplayName("뒤의 실행이 대신한 취소된 실행이 남았는지 안다")
    fun knowsReplacedRun() {
        fun isLeft(vararg runs: String): Boolean = HttpCiRuns(serve(200, """{"workflow_runs":[${runs.joinToString()}]}"""), ResourceCredentials(emptyMap())).hasReplacedRun(SAMPLE, "c1")
        val canceled: String = run(1, number = 4, conclusion = "cancelled", event = "push")

        assertTrue(isLeft(canceled, run(1, number = 5, conclusion = "success")))
        assertTrue(isLeft(canceled, run(1, number = 5, conclusion = "success", event = "push")))
        // 다시 돌려 통과하면 그 자리가 바뀐다.
        assertFalse(isLeft(run(1, number = 4, conclusion = "success", event = "push"), run(1, number = 5, conclusion = "success")))
        assertFalse(isLeft(canceled, run(2, number = 5, conclusion = "success")))
        assertFalse(isLeft())
    }

    // label을 붙일 때마다 도는 workflow는 if로 걸러 건너뛴다. 그 실행이 같은 commit에서 가장 뒤의 것이 된다.
    @Test
    @DisplayName("뒤의 실행이 건너뛰었으면 앞에서 정말 돈 것을 본다. 모두 건너뛰었으면 돌지 않은 것이다")
    fun looksBehindSkippedRuns() {
        listOf("skipped", "neutral").forEach { skipped ->
            fun after(conclusion: String?): CiStatus? = status(run(1, number = 4, conclusion = conclusion), run(1, number = 5, conclusion = skipped), run(2, conclusion = "success"))
            assertEquals(CiStatus.PASSED, after("success"))
            assertEquals(CiStatus.RUNNING, after(null))
            assertEquals(CiStatus.FAILED, after("failure"))
            assertEquals(CiStatus.STOPPED, after("cancelled"))
            assertEquals(CiStatus.STOPPED, after("action_required"))
            assertEquals(CiStatus.PASSED, after(skipped))
        }
        assertNull(status(run(1, number = 4, conclusion = "skipped"), run(1, number = 5, conclusion = "skipped")))
        // 앞의 것이 취소됐어도 다시 돌아 통과한 뒤에 건너뛴 것이면 막지 않는다.
        assertEquals(CiStatus.PASSED, status(run(1, number = 3, conclusion = "cancelled"), run(1, number = 4, conclusion = "success"), run(1, number = 5, conclusion = "skipped")))
        assertEquals(CiStatus.PASSED, status(run(1, number = 3, conclusion = "cancelled", event = "push"), run(1, number = 4, conclusion = "success"), run(1, number = 5, conclusion = "skipped")))
    }

    @Test
    @DisplayName("기준 branch의 CI는 push로 돈 것만 본다. 예약이나 댓글로 돈 것이 실패해도 상관없다")
    fun readsPushRuns() {
        val queries: MutableList<String> = mutableListOf()
        val api: GitHubApi = serve { address ->
            queries += address.rawQuery
            200 to """{"workflow_runs":[${run(1, conclusion = "failure", event = "push")}]}"""
        }
        assertEquals(CiStatus.FAILED, HttpCiRuns(api, ResourceCredentials(emptyMap())).readPushStatus(SAMPLE, "release/1&2", "c1"))
        assertEquals("per_page=100&page=1&head_sha=c1&event=push&branch=release%2F1%262", queries.single())
    }

    @Test
    @DisplayName("한 commit의 실행이 한 쪽을 넘으면 다음 쪽까지 본다. 뒤에 건너뛴 것이 많아도 앞의 실패를 놓치지 않는다")
    fun readsEveryRunOfCommit() {
        val pages: List<List<String>> = listOf((2..101).map { run(1, number = it, conclusion = "skipped") }, listOf(run(1, number = 1, conclusion = "failure"), run(2, conclusion = "success")))
        val api: GitHubApi = serve { address ->
            val page: Int = checkNotNull(Regex("""[?&]page=(\d+)""").find("?${address.rawQuery}")?.groupValues?.get(1)?.toInt()) { address.rawQuery }
            200 to """{"workflow_runs":[${pages[page - 1].joinToString()}]}"""
        }
        assertEquals(CiStatus.FAILED, HttpCiRuns(api, ResourceCredentials(emptyMap())).readStatus(SAMPLE, "c1"))
    }

    @Test
    @DisplayName("기준 branch의 CI는 하나라도 실패하면 다른 것을 기다리지 않는다. 실패한 workflow가 다시 통과해야 고쳐진 것이다")
    fun findsRecovered() {
        // commit마다 돈 것과, branch에서 가장 최근에 끝난 것.
        val failed: String = run(1, number = 1, conclusion = "failure", event = "push")
        val docs: String = run(2, number = 9, conclusion = "success", event = "push")
        var latest: List<String> = listOf(failed, docs)
        val ciRuns = HttpCiRuns(
            serve { address ->
                val runs: List<String> = when {
                    "status=completed" in address.rawQuery -> latest
                    "head_sha=c1" in address.rawQuery -> listOf(failed, run(2, number = 1, conclusion = null, event = "push"))
                    else -> listOf(docs)
                }
                200 to """{"workflow_runs":[${runs.joinToString()}]}"""
            },
            ResourceCredentials(emptyMap()),
        )
        fun recovered(): Set<String> = ciRuns.findRecovered(SAMPLE, "main", setOf("c1", "c2"))

        assertEquals(CiStatus.FAILED, ciRuns.readPushStatus(SAMPLE, "main", "c1"))
        // 문서만 고친 commit에서는 실패했던 것이 돌지 않았다. c2는 다시 돌려 통과한 것이다.
        assertEquals(setOf("c2"), recovered())
        listOf("cancelled", "skipped", "failure").forEach {
            latest = listOf(failed, docs, run(1, number = 5, conclusion = it, event = "push"))
            assertEquals(setOf("c2"), recovered(), it)
        }
        latest = listOf(failed, docs, run(1, number = 5, conclusion = "success", event = "push"))
        assertEquals(setOf("c1", "c2"), recovered())
    }

    @Test
    @DisplayName("실패한 실행을 다시 돌려 그 자리에 실패가 남지 않아도, 통과하지 않은 workflow가 뒤에 통과했는지로 고쳐졌는지 안다")
    fun findsRecoveredAfterRerun() {
        fun push(workflow: Int, number: Int, conclusion: String?): String = run(workflow, number = number, conclusion = conclusion, event = "push")
        fun recovered(commit: List<String>, later: List<String>): Boolean = HttpCiRuns(
            serve { address -> 200 to """{"workflow_runs":[${(if ("status=completed" in address.rawQuery) commit + later else commit).joinToString()}]}""" }, ResourceCredentials(emptyMap()),
        ).findRecovered(SAMPLE, "main", setOf("c1")).isNotEmpty()

        // 다시 돌린 것을 취소했거나, 다른 workflow는 뒤의 push가 취소했다. 뒤의 commit에서 모두 통과했다.
        assertTrue(recovered(listOf(push(1, 5, "cancelled")), listOf(push(1, 6, "success"))))
        assertTrue(recovered(listOf(push(1, 5, "success"), push(2, 5, "cancelled")), listOf(push(2, 6, "success"))))
        // 다시 돌리고 있거나 취소한 workflow가 뒤에서도 실패한다. 다른 것만 고쳐졌다.
        listOf(null, "cancelled").forEach {
            assertFalse(recovered(listOf(push(1, 5, it), push(2, 5, "failure")), listOf(push(1, 6, "failure"), push(2, 6, "success"))), it)
        }
        assertFalse(recovered(listOf(push(1, 5, "failure")), listOf(push(1, 6, "success"), push(1, 7, "startup_failure"))))
        // 앞서 통과한 것은 고쳐졌다는 말이 아니다.
        assertFalse(recovered(listOf(push(1, 5, "cancelled")), listOf(push(1, 4, "success"))))
        assertFalse(recovered(emptyList(), emptyList()))
        assertFalse(recovered(listOf(push(1, 5, "skipped")), emptyList()))
        // 건너뛴 것이 앞의 실패를 가리지 않는다.
        val hidden: List<String> = listOf(push(1, 5, "failure"), push(1, 6, "skipped"), push(2, 6, "success"))
        assertFalse(recovered(hidden, emptyList()))
        assertTrue(recovered(hidden, listOf(push(1, 7, "success"))))
    }

    @Test
    @DisplayName("다른 사람이 fork에서 같은 commit으로 연 PR의 실행은 보지 않는다")
    fun ignoresRunsOfForks() {
        val own: String = run(1, number = 4, conclusion = "success")

        assertEquals(CiStatus.PASSED, status(own, run(1, number = 5, conclusion = "failure", repo = "outsider/sample")))
        assertEquals(CiStatus.PASSED, status(own, run(2, number = 5, conclusion = "failure", repo = null)))
        assertNull(status(run(1, conclusion = "failure", repo = "outsider/sample")))

        val api: GitHubApi = serve { address ->
            200 to if (address.path.endsWith("/runs")) """{"workflow_runs":[$own,${run(2, conclusion = "failure", repo = "outsider/sample")}]}""" else error("fork의 실행을 읽었다: $address")
        }
        assertEquals(emptyList<FailedJob>(), HttpCiRuns(api, ResourceCredentials(emptyMap())).findFailedJobs(SAMPLE, "c1"))
    }

    @Test
    @DisplayName("실패한 job의 로그를 마지막 오류까지 읽는다. 로그를 둔 서버에는 token을 보내지 않고, 섞인 인증 정보를 가린다")
    fun readsFailedLog() {
        gitHub.ciOf = { "failure" }
        gitHub.ciLog = "\u001B[31mLoginTest\u001B[0m 실패 agent-secret\n##[error]Process completed with exit code 1.\n정리하는 단계\n##[error]Process completed with exit code 5.\nPost job cleanup."

        val job: FailedJob = ciRuns.findFailedJobs(SAMPLE, "c1").single()

        assertEquals("build 테스트", "${job.name} ${job.step}")
        assertEquals("LoginTest 실패 ***\n##[error]Process completed with exit code 1.\n정리하는 단계\n##[error]Process completed with exit code 5.", job.log)
        assertEquals(setOf<String?>(null), gitHub.logAuthorizations)
    }

    // 게임 스토어의 e2e는 통과해도 90만 자를 쓴다.
    @Test
    @DisplayName("실패한 뒤의 로그가 아주 길어도 실패한 테스트의 이름과 이유는 남긴다")
    fun keepsFailedTests() {
        gitHub.ciOf = { "failure" }
        fun noise(lines: Int): String = "테스트하는 프로그램의 log ${"x".repeat(80)}\n".repeat(lines)
        gitHub.ciLog = "LoginTest > 로그인한다() FAILED\n    java.lang.AssertionError at LoginTest.java:12\n${noise(10_000)}" +
            "##[error]Process completed with exit code 1.\nOrderTest > 주문한다() FAILED\n    java.lang.IllegalStateException at OrderTest.java:34\n${noise(500)}BUILD FAILED in 1m\n##[error]Process completed with exit code 1.\n${noise(10_000)}"

        val log: String = ciRuns.findFailedJobs(SAMPLE, "c1").single().log.orEmpty()

        assertTrue(log.startsWith("LoginTest > 로그인한다() FAILED\n    java.lang.AssertionError at LoginTest.java:12\nOrderTest > 주문한다() FAILED\n    java.lang.IllegalStateException at OrderTest.java:34\n…\n"), log.take(300))
        assertTrue(log.endsWith("BUILD FAILED in 1m\n##[error]Process completed with exit code 1."), log.takeLast(200))
        assertTrue(log.length <= 20_000)
    }

    @Test
    @DisplayName("오류 표시가 없으면 로그의 끝을 읽고, 길면 앞을 자른다")
    fun cutsLongLog() {
        gitHub.ciOf = { "timed_out" }
        gitHub.ciLog = List(200) { "😀".repeat(2000) }.joinToString("\n") + "\n끝"

        val log: String = ciRuns.findFailedJobs(SAMPLE, "c1").single().log.orEmpty()

        assertTrue(log.endsWith("\n끝"))
        assertTrue(log.length <= 20_000)
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(log))
    }

    @Test
    @DisplayName("GitHub가 거절하면 CI가 없는 것으로 보지 않고 예외를 던진다")
    fun failsOnError() {
        val denied = HttpCiRuns(serve(403, "{}"), ResourceCredentials(emptyMap()))

        assertThrows(IllegalStateException::class.java) { denied.readStatus(SAMPLE, "c1") }
        assertThrows(IllegalStateException::class.java) { denied.findFailedJobs(SAMPLE, "c1") }
    }

    @Test
    @DisplayName("기준 branch의 실패한 job은 그 branch에 push해 돌린 것만 읽는다")
    fun findsPushedFailedJobs() {
        val paths: MutableList<String> = CopyOnWriteArrayList()
        val api: GitHubApi = serve { address ->
            paths += "${address.path.substringAfter("/actions/")}?${address.rawQuery.orEmpty()}"
            when {
                address.path.endsWith("/runs") -> 200 to """{"workflow_runs":[${run(1, conclusion = "failure", event = "push")}]}"""
                address.path.endsWith("/jobs") -> 200 to """{"jobs":[{"id":7,"name":"release","conclusion":"failure"}]}"""
                else -> 404 to "{}"
            }
        }

        assertEquals(listOf("release"), HttpCiRuns(api, ResourceCredentials(emptyMap())).findFailedPushJobs(SAMPLE, "main", "c1").map { it.name })
        assertEquals("runs?per_page=100&page=1&head_sha=c1&event=push&branch=main", paths.first())
    }

    @Test
    @DisplayName("실패한 job이 100개 뒤에 있어도 찾고, 로그가 없는 job이 있어도 나머지로 고친다")
    fun findsEveryFailedJob() {
        fun jobs(vararg conclusions: Pair<Int, String>): String = conclusions.joinToString(",", """{"jobs":[""", "]}") { (id, conclusion) -> """{"id":$id,"name":"job $id","conclusion":"$conclusion"}""" }
        val api: GitHubApi = serve { address ->
            when {
                address.path.endsWith("/runs") -> 200 to """{"workflow_runs":[${run(1, conclusion = "failure")}]}"""
                address.path.endsWith("/jobs") && "&page=1" in address.query -> 200 to jobs(*Array(100) { it + 1 to "success" })
                address.path.endsWith("/jobs") -> 200 to jobs(101 to "failure", 102 to "success", 103 to "failure")
                // 103번의 로그는 주소만 있고 거기에 없다.
                else -> (if ("101" in address.path) 410 else if ("103" in address.path) 302 else 404) to "{}"
            }
        }

        val jobs: List<FailedJob> = HttpCiRuns(api, ResourceCredentials(emptyMap())).findFailedJobs(SAMPLE, "c1")

        assertEquals(listOf("job 101 null", "job 103 null"), jobs.map { "${it.name} ${it.log}" })
    }

    @Test
    @DisplayName("로그가 없는 job이 앞에 많아도 로그가 있는 것을 먼저 넘긴다. 로그는 20개까지만 읽어 본다")
    fun prefersJobsWithLogs() {
        val reads = AtomicInteger()
        fun find(count: Int, logged: Set<Int>): List<String> {
            val api: GitHubApi = serve { address ->
                when {
                    address.path.endsWith("/runs") -> 200 to """{"workflow_runs":[${run(1, conclusion = "failure")}]}"""
                    address.path.endsWith("/jobs") -> 200 to (1..count).joinToString(",", """{"jobs":[""", "]}") { """{"id":$it,"name":"job $it","conclusion":"failure","steps":[]}""" }
                    address.path.endsWith("/logs") -> {
                        reads.incrementAndGet()
                        (if (address.path.split("/").dropLast(1).last().toInt() in logged) 302 else 404) to "{}"
                    }
                    else -> 200 to "로그"
                }
            }
            return HttpCiRuns(api, ResourceCredentials(emptyMap())).findFailedJobs(SAMPLE, "c1").map { "${it.name} ${it.log}" }
        }

        assertEquals(listOf("job 6 로그", "job 1 null", "job 2 null", "job 3 null", "job 4 null"), find(count = 6, logged = setOf(6)))
        reads.set(0)
        assertEquals(5, find(count = 30, logged = (1..30).toSet()).size)
        assertEquals(5, reads.getAndSet(0))
        assertEquals(5, find(count = 30, logged = emptySet()).size)
        assertEquals(20, reads.get())
    }

    private fun run(
        workflow: Int,
        conclusion: String?,
        number: Int = 1,
        event: String = "pull_request",
        status: String = if (conclusion == null) "queued" else "completed",
        repo: String? = "octo/sample",
    ): String {
        return """{"id":$number,"workflow_id":$workflow,"run_number":$number,"event":"$event","head_repository":${repo?.let { """{"full_name":"$it"}""" }},"status":"$status","conclusion":${conclusion?.let { "\"$it\"" }}}"""
    }

    private fun status(vararg runs: String): CiStatus? =
        HttpCiRuns(serve(200, """{"total_count":${runs.size},"workflow_runs":[${runs.joinToString(",")}]}"""), ResourceCredentials(emptyMap())).readStatus(SAMPLE, "c1")

    // 어떤 요청에도 이렇게 답한다.
    private fun serve(status: Int, body: String): GitHubApi = serve { status to body }

    private fun serve(answer: (URI) -> Pair<Int, String>): GitHubApi {
        server?.stop(0)
        val started: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server = it }
        started.createContext("/") { exchange ->
            val (status: Int, body: String) = answer(exchange.requestURI)
            exchange.responseHeaders.add("Content-Type", "application/json")
            if (status == 302) exchange.responseHeaders.add("Location", "http://127.0.0.1:${started.address.port}/log")
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        started.start()
        return testGitHubApi("http://127.0.0.1:${started.address.port}")
    }
}
