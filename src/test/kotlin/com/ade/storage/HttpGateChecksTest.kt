package com.ade.storage

import com.ade.domain.*
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class HttpGateChecksTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val repo = RepositoryRef("octo/sample")
    private val ctx = GateContext(1, 12, "abc", "main", "def", 2, ReviewGate("p", approverId = 7, jobs = setOf("ci")), 42)
    private val credentials = object : GitHubCredentialProvider by FixedCredentialProvider("normal") {
        override fun checksAccess(repository: RepositoryRef) = GitHubAccess(repository.name, "checks")
    }
    private val checks = HttpGateChecks(GitHubApi(GitHubEndpoint("http://127.0.0.1:${server.address.port}", ""), credentials))
    private val json = JsonMapper.builder().build()
    private val runs = mutableListOf<String>()
    private var job = "success"
    private var bypass = "[]"
    private var number = 12

    init {
        server.createContext("/repos/octo/sample/") { request ->
            val path = request.requestURI.path.substringAfter("/sample")
            val token = if (path.contains("/check-runs")) "checks" else "normal"
            if (request.requestHeaders.getFirst("Authorization") != "Bearer $token") {
                request.sendResponseHeaders(403, -1)
                request.close()
                return@createContext
            }
            val body = when {
                path == "/issues/12/events" -> """[
                    {"event":"review_dismissed","actor":{"id":17,"login":"owner"},"created_at":"2026-05-01T01:00:00Z",
                     "dismissed_review":{"review_id":21,"state":"approved","dismissal_message":"새 검토가 필요합니다."}},
                    {"event":"labeled","actor":{"id":19}}
                ]"""
                path == "/check-runs" -> {
                    val run = json.readTree(request.requestBody)
                    runs.add(run.toString().dropLast(1) + ""","app":{"id":42},"id":${runs.size + 1}}""")
                    "{}"
                }
                path.endsWith("/check-runs") -> """{"check_runs":$runs}"""
                path.endsWith("/runs") -> """{"workflow_runs":[{"id":5,"run_attempt":2,"head_sha":"abc","event":"pull_request","status":"completed","conclusion":"success","pull_requests":[{"number":$number,"base":{"repo":{"id":1},"ref":"main","sha":"def"}}]}]}"""
                path.endsWith("/5/attempts/2/jobs") -> """{"jobs":[{"name":"ci","conclusion":"$job"}]}"""
                path == "/rules/branches/main" -> """[{"ruleset_id":1,"type":"pull_request"},{"ruleset_id":1,"type":"deletion"},{"ruleset_id":1,"type":"non_fast_forward"},
                    {"ruleset_id":1,"type":"required_status_checks","parameters":{"strict_required_status_checks_policy":true,"required_status_checks":[{"context":"ci","integration_id":15368},{"context":"ADE / Review","integration_id":42},{"context":"ADE / Merge Policy","integration_id":42}]}},
                    {"ruleset_id":2,"type":"update"}]"""
                path == "/rulesets/1" -> """{"enforcement":"active","bypass_actors":$bypass}"""
                path == "/rulesets/2" -> """{"enforcement":"active","bypass_actors":[{"actor_type":"Integration","actor_id":42,"bypass_mode":"pull_request"}]}"""
                else -> "{}"
            }.toByteArray()
            request.responseHeaders.add("Content-Type", "application/json")
            request.sendResponseHeaders(200, body.size.toLong())
            request.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun recordsDismissalSeparatelyFromApproval() {
        val dismissed = checks.dismissals(repo, 12)
        assertEquals(setOf(21L), dismissed.keys)
        assertEquals(GateDismissal(17, "owner", "approved", "새 검토가 필요합니다.", Instant.parse("2026-05-01T01:00:00Z")), dismissed[21L])
        val reviewer = IssueAuthor("reviewer", "OWNER", 7)
        val at = Instant.parse("2026-04-30T01:00:00Z")
        fun review(state: ReviewState, id: Long) = Remark("url-$id", reviewer, "확인했습니다.", at, review = SubmittedReview(state, "abc", id))
        val approved = GateReview.from(review(ReviewState.APPROVED, 21), dismissed)
        assertEquals(7L, approved.actor)
        assertEquals(at, approved.at)
        assertEquals("확인했습니다.", approved.reason)
        assertNull(approved.dismissal)
        assertEquals(dismissed[21L], GateReview.from(review(ReviewState.DISMISSED, 21), dismissed).dismissal)
        assertNull(GateReview.from(review(ReviewState.DISMISSED, 22), dismissed).dismissal)
    }

    @Test
    fun onlyCurrentPrAttemptPasses() {
        assertEquals(GateCi("5/2", true, true), checks.ci(repo, ctx))
        assertNull(checks.ci(repo, ctx.copy(base = "new-base")))
        job = "skipped"
        assertFalse(checkNotNull(checks.ci(repo, ctx)).passed)
        number = 13
        assertNull(checks.ci(repo, ctx))
    }

    @Test
    fun requiresSeparateRulesAndPinnedApps() {
        assertTrue(checks.protectedByRules(repo, ctx))
        assertFalse(checks.protectedByRules(repo, ctx.copy(appId = 9)))
        bypass = """[{"actor_type":"Integration","actor_id":42}]"""
        assertFalse(checks.protectedByRules(repo, ctx))
    }

    @Test
    fun repeatsOnlyMissingChecksAfterRestart() {
        val record = GateRecord(ctx, Instant.EPOCH, 0, ReviewDecision(GateStatus.SUCCESS, GateStatus.SUCCESS, "통과"))
        val entry = GateEntry("token", record, false, null)
        checks.publish(repo, entry)
        assertEquals(2, runs.size)
        runs.removeLast()
        assertFalse(checks.confirmed(repo, entry))
        checks.publish(repo, entry)
        checks.publish(repo, entry)
        assertEquals(2, runs.size)
        assertTrue(checks.confirmed(repo, entry))
        assertFalse(checks.confirmed(repo, entry.copy(id = "new")))
    }
}
