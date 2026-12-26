package com.ade.storage

import com.ade.domain.CiStatus
import com.ade.domain.FailedJob
import com.ade.domain.GitHubConnection
import com.ade.domain.ResourceCredentials
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class HttpCiRunsTest {
    private val gitHub = FakeGitHub()
    private val ciRuns = HttpCiRuns(gitHub.connection(), ResourceCredentials(mapOf("a" to "agent-secret")))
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
    @DisplayName("다른 사람이 fork에서 같은 commit으로 연 PR의 실행은 보지 않는다")
    fun ignoresRunsOfForks() {
        val own: String = run(1, number = 4, conclusion = "success")

        assertEquals(CiStatus.PASSED, status(own, run(1, number = 5, conclusion = "failure", repo = "outsider/sample")))
        assertEquals(CiStatus.PASSED, status(own, run(2, number = 5, conclusion = "failure", repo = null)))
        assertNull(status(run(1, conclusion = "failure", repo = "outsider/sample")))

        val connection: GitHubConnection = serve { address ->
            200 to if (address.path.endsWith("/runs")) """{"workflow_runs":[$own,${run(2, conclusion = "failure", repo = "outsider/sample")}]}""" else error("fork의 실행을 읽었다: $address")
        }
        assertEquals(emptyList<FailedJob>(), HttpCiRuns(connection, ResourceCredentials(emptyMap())).findFailedJobs("octo/sample", "c1"))
    }

    @Test
    @DisplayName("실패한 job의 로그를 마지막 오류까지 읽는다. 로그를 둔 서버에는 token을 보내지 않고, 섞인 인증 정보를 가린다")
    fun readsFailedLog() {
        gitHub.ciOf = { "failure" }
        val time = "2026-12-24T22:00:00.1234567Z "
        val before: List<String> = (1..1000).map { "${time}줄 $it" }
        gitHub.ciLog = (before + "$time\u001B[31mLoginTest\u001B[0m 실패 agent-secret" + "$time##[error]Process completed with exit code 1." + "${time}Post job cleanup.").joinToString("\n")

        val job: FailedJob = ciRuns.findFailedJobs("octo/sample", "c1").single()

        assertEquals("build 테스트", "${job.name} ${job.step}")
        assertTrue(job.log.startsWith("줄 703\n"), job.log.take(50))
        assertTrue(job.log.endsWith("줄 1000\nLoginTest 실패 ***\n##[error]Process completed with exit code 1."), job.log.takeLast(200))
        assertEquals(setOf<String?>(null), gitHub.logAuthorizations)
    }

    @Test
    @DisplayName("오류 표시가 없으면 로그의 끝을 읽고, 길면 앞을 자른다")
    fun cutsLongLog() {
        gitHub.ciOf = { "timed_out" }
        gitHub.ciLog = List(200) { "😀".repeat(2000) }.joinToString("\n") + "\n끝"

        val log: String = ciRuns.findFailedJobs("octo/sample", "c1").single().log

        assertTrue(log.endsWith("\n끝"))
        assertTrue(log.length <= 20_000)
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(log))
    }

    @Test
    @DisplayName("GitHub가 거절하면 CI가 없는 것으로 보지 않고 예외를 던진다")
    fun failsOnError() {
        val denied = HttpCiRuns(serve(403, "{}"), ResourceCredentials(emptyMap()))

        assertThrows(IllegalStateException::class.java) { denied.readStatus("octo/sample", "c1") }
        assertThrows(IllegalStateException::class.java) { denied.findFailedJobs("octo/sample", "c1") }
    }

    @Test
    @DisplayName("실패한 job이 100개 뒤에 있어도 찾고, 로그가 없는 job이 있어도 나머지로 고친다")
    fun findsEveryFailedJob() {
        fun jobs(vararg conclusions: Pair<Int, String>): String = conclusions.joinToString(",", """{"jobs":[""", "]}") { (id, conclusion) -> """{"id":$id,"name":"job $id","conclusion":"$conclusion"}""" }
        val connection: GitHubConnection = serve { address ->
            when {
                address.path.endsWith("/runs") -> 200 to """{"workflow_runs":[${run(1, conclusion = "failure")}]}"""
                address.path.endsWith("/jobs") && "&page=1" in address.query -> 200 to jobs(*Array(100) { it + 1 to "success" })
                address.path.endsWith("/jobs") -> 200 to jobs(101 to "failure", 102 to "success", 103 to "failure")
                else -> (if ("101" in address.path) 404 else 410) to "{}"
            }
        }

        val jobs: List<FailedJob> = HttpCiRuns(connection, ResourceCredentials(emptyMap())).findFailedJobs("octo/sample", "c1")

        assertEquals(listOf("job 101 (로그가 없다)", "job 103 (로그가 없다)"), jobs.map { "${it.name} ${it.log}" })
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
        HttpCiRuns(serve(200, """{"total_count":${runs.size},"workflow_runs":[${runs.joinToString(",")}]}"""), ResourceCredentials(emptyMap())).readStatus("octo/sample", "c1")

    // 어떤 요청에도 이렇게 답한다.
    private fun serve(status: Int, body: String): GitHubConnection = serve { status to body }

    private fun serve(answer: (URI) -> Pair<Int, String>): GitHubConnection {
        server?.stop(0)
        val started: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server = it }
        started.createContext("/") { exchange ->
            val (status: Int, body: String) = answer(exchange.requestURI)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        started.start()
        return GitHubConnection("http://127.0.0.1:${started.address.port}", "", "token")
    }
}
