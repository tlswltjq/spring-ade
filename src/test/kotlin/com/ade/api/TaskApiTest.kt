package com.ade.api

import com.ade.MySqlTestConfiguration
import com.ade.application.RegisterAgent
import com.ade.domain.CancelSignal
import com.ade.domain.CancelSignals
import com.ade.domain.TaskId
import com.ade.testAgent
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

// 실제 포트에 서버를 띄우고 HTTP로 두드린다. 메서드 이름은 ASCII로 둔다(AdeApplicationTest와 같은 이유).
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TaskApiTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val cancelSignals: CancelSignals,
    @param:Autowired private val registerAgent: RegisterAgent,
) {
    private val http: HttpClient = HttpClient.newHttpClient()
    private val json = ObjectMapper()

    @BeforeEach
    fun clean() {
        listOf("check_progress", "attempt_activity", "task_attempt_check", "task_attempt_usage", "task_attempt_quota", "task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task").forEach { jdbcClient.sql("delete from $it").update() }
        listOf("kotlin-backend", "other").forEach { registerAgent.execute(testAgent(name = it)) }
    }

    @Test
    @DisplayName("접수하면 201과 QUEUED 작업을 돌려주고, 그 id로 조회된다")
    fun submitsTask() {
        val response: HttpResponse<String> = post("""{"repo":"octo/sample","issue":535}""")

        assertEquals(201, response.statusCode())
        val body: JsonNode = json.readTree(response.body())
        val id: String = body.get("id").asString()
        assertTrue(id.startsWith("tsk_"))
        assertEquals("/tasks/$id", response.headers().firstValue("Location").orElse(null))
        assertEquals("octo/sample", body.get("repo").asString())
        assertEquals(535, body.get("issue").asInt())
        assertTrue(body.get("scope").isNull)
        assertTrue(body.get("instruction").isNull)
        assertEquals("kotlin-backend", body.get("agent").asString())
        assertEquals("develop", body.get("baseBranch").asString())
        assertEquals("QUEUED", body.get("status").asString())
        assertTrue(body.get("failureReason").isNull)
        assertTrue(body.get("prUrl").isNull)

        val found: HttpResponse<String> = get("/tasks/$id")
        assertEquals(200, found.statusCode())
        assertEquals(withAttempts(body), json.readTree(found.body()))
    }

    @Test
    @DisplayName("인계 조회는 작업을 바꾸지 않고 현재 차례를 알려 준다. 지시와 실행 기록의 본문은 싣지 않는다")
    fun readsHandoff() {
        val id = json.readTree(post("""{"repo":"octo/sample","issue":535,"instruction":"private-instruction"}""").body())["id"].asString()
        val before = get("/tasks/$id").body()
        val handoff = handoff(id)
        assertEquals(id, handoff["id"].asString())
        assertEquals("ade/task-$id", handoff["branch"].asString())
        assertEquals(535, handoff["issue"].asInt())
        assertEquals("QUEUE", handoff["turn"].asString())
        assertEquals("ADE", handoff["mover"].asString())
        assertTrue(handoff["headCommit"].isNull && handoff["lastAttempt"].isNull)
        assertTrue(!handoff.has("instruction") && !handoff.toString().contains("private-instruction"))
        assertEquals(before, get("/tasks/$id").body())
        assertProblem(get("/tasks/tsk_none/handoff"), 404, "ADE-003")
    }

    private fun handoff(id: String): JsonNode {
        val response = get("/tasks/$id/handoff")
        assertEquals(200, response.statusCode())
        return json.readTree(response.body())
    }

    @Test
    @DisplayName("조회하면 시도를 번호 순서로 돌려준다. 시도마다 모델별 token과 한도가 있고, 모르는 값은 null이다")
    fun returnsAttempts() {
        val id: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        jdbcClient.sql(
            """
            insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, image,
                cli_version, session_id, started_at, finished_at, failure_reason, final_response, usage_complete) values
                ('att_2', :id, 2, 'RUNNING', 'kotlin', 'CLAUDE_CLI', 'm1', 'main', 'API_KEY', null, null, null, '2026-01-01 00:01:00', null, null, null, null),
                ('att_1', :id, 1, 'TIMED_OUT', 'kotlin', 'CLAUDE_CLI', 'm1', 'main', 'SUBSCRIPTION', 'ade-agent', '1.2.3', 's1',
                    '2026-01-01 00:00:00', '2026-01-01 00:00:30', '시간 초과', '응답', false)
            """,
        ).param("id", id).update()
        jdbcClient.sql("insert into task_attempt_usage values ('att_1', 'm2', 5, 6, 7, 8, null), ('att_1', 'm1', 1, 2, 3, 4, 0.0125)").update()
        jdbcClient.sql(
            "insert into task_attempt_quota values ('att_1', 'seven_day', null, null, null, null, 'main', '2026-01-01 00:00:30'), " +
                "('att_1', 'five_hour', 0.41, 0.43, 'allowed', '2026-01-01 05:00:00', 'main', '2026-01-01 00:00:30')",
        ).update()

        jdbcClient.sql("insert into task_attempt_check (attempt_id, check_order, directory, command) values ('att_1', 1, 'gateway', './gradlew test'), ('att_1', 0, 'auth', './gradlew unitTest')").update()

        // 하나라도 실패했으면 통과한 것도 checks에 넣지 않는다.
        jdbcClient.sql("update task_attempt set verified_at = '2026-01-01 00:02:00', changed_files = 3 where id = 'att_2'").update()
        jdbcClient.sql("insert into task_attempt_check values ('att_2', 0, 'auth', 'make a', 'PASSED', null), ('att_2', 1, 'auth', 'make b', 'FAILED', 'exit 1')").update()

        val detail: JsonNode = json.readTree(get("/tasks/$id").body())
        val last = handoff(id)["lastAttempt"]
        assertEquals(2, last["number"].asInt())
        assertEquals("RUNNING", last["status"].asString())
        assertTrue(!last.has("sessionId") && !last.has("finalResponse"))
        // 도는 시도(att_2)의 것만 준다.
        assertTrue(detail.get("activity").isNull)
        jdbcClient.sql("insert into attempt_activity values ('att_1', 'READ', 'a.kt', 9, '2026-01-01 00:00:20'), ('att_2', 'COMMAND', './gradlew test', 3, '2026-01-01 00:01:30')").update()
        assertEquals(json.readTree("""{"kind":"COMMAND","target":"./gradlew test","count":3,"at":"2026-01-01T00:01:30Z"}"""), json.readTree(get("/tasks/$id").body()).get("activity"))
        assertTrue(detail.get("check").isNull)
        jdbcClient.sql("update task set status = 'RUNNING'").update()
        jdbcClient.sql("insert into check_progress values ('att_2', 3, 7, 'order', '2026-01-01 00:03:00')").update()
        assertEquals(json.readTree("""{"number":3,"total":7,"directory":"order","startedAt":"2026-01-01T00:03:00Z"}"""), json.readTree(get("/tasks/$id").body()).get("check"))
        val attempts: JsonNode = detail.get("attempts")

        assertEquals(
            json.readTree(
                """
                [{"id":"att_1","number":1,"fixNumber":0,"status":"TIMED_OUT","agent":"kotlin","agentVersion":null,"model":"m1","resource":"main","resourceReason":null,"billing":"SUBSCRIPTION",
                  "image":"ade-agent","cliVersion":"1.2.3","sessionId":"s1","startedAt":"2026-01-01T00:00:00Z","finishedAt":"2026-01-01T00:00:30Z",
                  "failureReason":"시간 초과","finalResponse":"응답",
                  "usage":{"complete":false,"models":[
                    {"model":"m1","inputTokens":1,"outputTokens":2,"cacheReadTokens":3,"cacheWriteTokens":4,"estimatedCostUsd":0.012500},
                    {"model":"m2","inputTokens":5,"outputTokens":6,"cacheReadTokens":7,"cacheWriteTokens":8,"estimatedCostUsd":null}]},
                  "quotas":[
                    {"window":"five_hour","firstUtilization":0.410000,"lastUtilization":0.430000,"status":"allowed","resetsAt":"2026-01-01T05:00:00Z"},
                    {"window":"seven_day","firstUtilization":null,"lastUtilization":null,"status":null,"resetsAt":null}],
                  "checks":[{"directory":"auth","command":"./gradlew unitTest"},{"directory":"gateway","command":"./gradlew test"}],"verification":null},
                 {"id":"att_2","number":2,"fixNumber":0,"status":"RUNNING","agent":"kotlin","agentVersion":null,"model":"m1","resource":"main","resourceReason":null,"billing":"API_KEY",
                  "image":null,"cliVersion":null,"sessionId":null,"startedAt":"2026-01-01T00:01:00Z","finishedAt":null,
                  "failureReason":null,"finalResponse":null,"usage":null,"quotas":[],"checks":[],
                  "verification":{"verifiedAt":"2026-01-01T00:02:00Z","changedFiles":3,"skip":null,"checks":[{"directory":"auth","command":"make a","outcome":"PASSED","reason":null},{"directory":"auth","command":"make b","outcome":"FAILED","reason":"exit 1"}]}}]
                """,
            ),
            attempts,
        )
    }

    @Test
    @DisplayName("기다리는 작업이 지금 실행될 수 없으면 자원마다 이유와 다시 쓸 수 있는 시각을 돌려준다. 실행할 수 있거나 기다리는 작업이 아니면 null이다")
    fun returnsWhatTaskWaitsFor() {
        fun waiting(id: String): String = json.readTree(get("/tasks/$id").body()).get("waiting").toString()
        val first: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        val second: String = json.readTree(post("""{"repo":"octo/sample","issue":2}""").body()).get("id").asString()
        assertEquals("null", waiting(first))

        jdbcClient.sql("update task set status = 'RUNNING' where id = ?").param(first).update()
        jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at) " +
                "values ('att_1', ?, 1, 'RUNNING', 'a', 'CLAUDE_CLI', 'm', 'claude-main', 'SUBSCRIPTION', utc_timestamp(6))",
        ).param(first).update()
        assertEquals("null", waiting(first))
        assertEquals("""{"agentRegistered":true,"resources":[{"name":"claude-main","reason":"CONCURRENCY","until":null}],"after":[],"stoppedBy":[],"restored":false,"disk":null}""", waiting(second))

        assertEquals(waiting(second), handoff(second)["waiting"].toString())
        jdbcClient.sql("update task_attempt set status = 'SUCCEEDED', finished_at = utc_timestamp(6)").update()
        jdbcClient.sql("insert into task_attempt_quota select id, 'five_hour', 0.1, 0.95, 'allowed', '2100-01-01 05:00:00', resource_name, finished_at from task_attempt").update()
        assertEquals("""{"agentRegistered":true,"resources":[{"name":"claude-main","reason":"QUOTA","until":"2100-01-01T05:00:00Z"}],"after":[],"stoppedBy":[],"restored":false,"disk":null}""", waiting(second))
        assertEquals(waiting(second), handoff(second)["waiting"].toString())
        // 앞의 작업은 agent가 이미 끝나 자원이 필요 없다.
        jdbcClient.sql("update task set status = 'QUEUED'").update()
        assertEquals("null", waiting(first))
    }

    @Test
    @DisplayName("after를 적으면 그 작업이 끝날 때까지 무엇을 기다리는지 돌려준다. 그 작업의 PR이 병합되면 기다리지 않는다")
    fun waitsForPriorTask() {
        fun waiting(id: String): JsonNode = json.readTree(get("/tasks/$id").body()).get("waiting")
        val first: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        val body = """{"repo":"octo/sample","issue":2,"after":"$first"}"""
        val second: JsonNode = json.readTree(post(body).body())
        val id: String = second.get("id").asString()

        assertEquals(first, second.get("after").single().asString())
        assertEquals("""{"agentRegistered":true,"resources":[],"after":[{"id":"$first","status":"QUEUED","pullRequestState":null,"prUrl":null}],"stoppedBy":[],"restored":false,"disk":null}""", waiting(id).toString())
        assertEquals(200, post(body).statusCode())
        assertProblem(post("""{"repo":"octo/sample","issue":2}"""), 409, "ADE-032")

        jdbcClient.sql("update task set status = 'PR_OPENED', pr_url = 'https://github.com/octo/sample/pull/3' where id = ?").param(first).update()
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values (?, 3, 'CLOSED', 0, utc_timestamp(6), utc_timestamp(6))").param(first).update()
        assertEquals("PR_OPENED CLOSED", waiting(id).get("after").single().let { "${it.get("status").asString()} ${it.get("pullRequestState").asString()}" })
        assertEquals(first, waiting(id).get("stoppedBy").single().get("id").asString())
        assertEquals(first, handoff(id)["waiting"]["stoppedBy"].single()["id"].asString())
        jdbcClient.sql("update pull_request set head_commit = 'abc123'").update()
        val prior = handoff(first)
        assertEquals(3, prior["pullRequest"].asInt())
        assertEquals("CLOSED", prior["pullRequestState"].asString())
        assertEquals("abc123", prior["headCommit"].asString())
        jdbcClient.sql("update pull_request set state = 'MERGED'").update()
        assertTrue(waiting(id).isNull)

        // 병합한 뒤의 CI. 확인하지 않은 것은 통과한 것과 다르다.
        fun afterMerge(): String = json.readTree(get("/tasks/$first").body()).get("pullRequest").let { "${it.get("afterMergeStatus")} ${it.get("afterMergeRecovered")}" }
        assertEquals("null false", afterMerge())
        jdbcClient.sql("update pull_request set after_status = 'FAILED', after_since = utc_timestamp(6), after_recovered_at = utc_timestamp(6)").update()
        assertEquals("\"FAILED\" true", afterMerge())
    }

    @Test
    @DisplayName("없는 작업이나 저장소, 기준 branch가 다른 작업, 이슈와 범위가 같은 작업을 after에 적으면 422다")
    fun rejectsPriorTask() {
        val id: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        fun submitAfter(issue: Int, after: String): HttpResponse<String> = post("""{"repo":"octo/sample","issue":$issue,"after":"$after"}""")
        jdbcClient.sql("update task set repo = 'octo/sample', base_branch = 'main'").update()
        assertProblem(submitAfter(2, id), 422, "ADE-031")
        jdbcClient.sql("update task set base_branch = 'develop', status = 'PR_OPENED'").update()
        assertProblem(submitAfter(1, id), 422, "ADE-031")
        assertEquals(201, submitAfter(2, id).statusCode())
        jdbcClient.sql("update task set repo = 'octo/other'").update()
        listOf(id, "tsk_none", "").forEach { assertProblem(submitAfter(3, it), 422, "ADE-031") }
    }

    @Test
    @DisplayName("after에 배열로 여럿을 적으면 모두 기다린다. 하나라도 이을 수 없거나 모양이 틀리면 아무것도 접수하지 않는다")
    fun waitsForSeveral() {
        val (first: String, second: String) = (1..2).map { json.readTree(post("""{"repo":"octo/sample","issue":$it}""").body()).get("id").asString() }
        fun submitAfter(issue: Int, after: String): HttpResponse<String> = post("""{"repo":"octo/sample","issue":$issue,"after":$after}""")

        listOf("[\"$first\", null]" to "ADE-001", "[${(1..51).joinToString { "\"tsk_$it\"" }}]" to "ADE-001").forEach { (after, code) -> assertProblem(submitAfter(3, after), 400, code) }
        assertProblem(submitAfter(3, """["$first", "tsk_none"]"""), 422, "ADE-031")
        assertEquals(400, submitAfter(3, """{"id": "$first"}""").statusCode())
        assertEquals(2, jdbcClient.sql("select count(*) from task").query(Int::class.java).single())

        val submitted: HttpResponse<String> = submitAfter(3, """["$first", "$second"]""")
        assertEquals(201, submitted.statusCode())
        val task: JsonNode = json.readTree(submitted.body())
        assertEquals(listOf(first, second), task.get("after").toList().map { it.asString() })
        fun waiting(): JsonNode = json.readTree(get("/tasks/${task.get("id").asString()}").body()).get("waiting")
        assertEquals(listOf(first, second), waiting().get("after").toList().map { it.get("id").asString() })
        jdbcClient.sql("update task set status = 'FAILED' where id = ?").param(second).update()
        assertEquals(listOf(second), waiting().get("stoppedBy").toList().map { it.get("id").asString() })
        assertEquals(200, submitAfter(3, """["$second", "$first"]""").statusCode())
        assertProblem(submitAfter(3, "\"$first\""), 409, "ADE-032")
        assertEquals(0, json.readTree(submitAfter(4, "[]").body()).get("after").size())
    }

    @Test
    @DisplayName("자원마다 실행 중인 수, 남은 예산, 마지막으로 읽은 한도와 한도에 걸린 때를 돌려준다. 인증 정보는 없다")
    fun returnsResources() {
        post("""{"repo":"octo/sample","issue":1}""")
        fun insert(number: Int, status: String, resource: String, finishedAt: String?, reservedUsd: String?, chargedUsd: String?) = jdbcClient.sql(
            "insert into task_attempt (id, task_id, attempt_number, status, agent_name, executor, model, resource_name, billing, started_at, finished_at, " +
                "reserved_usd, charged_usd) select concat('att_', :number), id, :number, :status, 'a', 'CLAUDE_CLI', 'm', :resource, 'API_KEY', " +
                "utc_timestamp(6), :finishedAt, :reservedUsd, :chargedUsd from task",
        ).param("number", number).param("status", status).param("resource", resource).param("finishedAt", finishedAt)
            .param("reservedUsd", reservedUsd).param("chargedUsd", chargedUsd).update()
        insert(1, "SUCCEEDED", "anthropic-key", "2026-01-01 00:00:00", "6", "1.5")
        insert(2, "RUNNING", "anthropic-key", null, "6", null)
        insert(3, "SUCCEEDED", "claude-main", "2026-01-01 00:00:00", null, null)
        insert(4, "LIMIT_EXCEEDED", "claude-main", "2026-01-02 00:00:00", null, null)
        jdbcClient.sql(
            "insert into task_attempt_quota values ('att_3', 'five_hour', 0.1, 0.2, 'allowed', '2026-01-01 05:00:00', 'claude-main', '2026-01-01 00:00:00'), " +
                "('att_3', 'seven_day', 0.3, 0.4, 'allowed', null, 'claude-main', '2026-01-01 00:00:00'), " +
                "('att_4', 'five_hour', 0.5, 0.6, 'allowed', '2026-01-02 05:00:00', 'claude-main', '2026-01-02 00:00:00'), " +
                "('att_4', 'seven_day_opus', 0.9, 0.9, 'rejected', '2026-01-02 06:00:00', 'claude-main', '2026-01-02 00:00:00')",
        ).update()

        val response: HttpResponse<String> = get("/resources")

        assertEquals(200, response.statusCode())
        assertEquals(
            json.readTree(
                """
                [{"name":"claude-main","type":"CLAUDE_SUBSCRIPTION","concurrency":1,"running":0,"budget":null,"quotas":[
                    {"window":"five_hour","utilization":0.600000,"status":"allowed","resetsAt":"2026-01-02T05:00:00Z","readAt":"2026-01-02T00:00:00Z"},
                    {"window":"seven_day","utilization":0.400000,"status":"allowed","resetsAt":null,"readAt":"2026-01-01T00:00:00Z"},
                    {"window":"seven_day_opus","utilization":0.900000,"status":"rejected","resetsAt":"2026-01-02T06:00:00Z","readAt":"2026-01-02T00:00:00Z"}],
                  "lastLimit":{"hitAt":"2026-01-02T00:00:00Z","pausedUntil":"2026-01-02T06:00:00Z"}},
                 {"name":"anthropic-key","type":"ANTHROPIC_API_KEY","concurrency":5,"running":1,
                  "budget":{"totalUsd":100,"reservedUsd":6.000000,"usedUsd":1.500000,"remainingUsd":92.500000},"quotas":[],"lastLimit":null},
                 {"name":"openai-key","type":"OPENAI_API_KEY","concurrency":1,"running":0,
                  "budget":{"totalUsd":100,"reservedUsd":0.0,"usedUsd":0.0,"remainingUsd":100.0},"quotas":[],"lastLimit":null}]
                """,
            ),
            json.readTree(response.body()),
        )
    }

    @Test
    @DisplayName("진행 중인 작업이 있는 이슈를 다시 접수하면 200과 그 작업을 돌려주고 행은 하나다")
    fun returnsActiveTaskOnResubmit() {
        val first: JsonNode = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body())

        for (status: String in listOf("QUEUED", "RUNNING", "PUSHED")) {
            jdbcClient.sql("update task set status = ?").param(status).update()
            val again: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1}""")
            assertEquals(200, again.statusCode())
            assertEquals(first.get("id"), json.readTree(again.body()).get("id"))
        }
        assertEquals(1, count())
    }

    @Test
    @DisplayName("끝난 작업(FAILED, PR_OPENED, NO_CHANGES)만 있는 이슈는 새 작업으로 접수된다")
    fun submitsNewTaskAfterFinished() {
        val first: JsonNode = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body())
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = 'x'").update()

        val second: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1}""")
        assertEquals(201, second.statusCode())
        assertNotEquals(first.get("id"), json.readTree(second.body()).get("id"))
        jdbcClient.sql("update task set status = 'PR_OPENED' where status = 'QUEUED'").update()

        assertEquals(201, post("""{"repo":"octo/sample","issue":1}""").statusCode())
        jdbcClient.sql("update task set status = 'NO_CHANGES' where status = 'QUEUED'").update()

        assertEquals(201, post("""{"repo":"octo/sample","issue":1}""").statusCode())
        assertEquals(4, count())
    }

    @Test
    @DisplayName("다른 이슈는 따로 접수된다")
    fun submitsOtherIssueSeparately() {
        assertEquals(201, post("""{"repo":"octo/sample","issue":1}""").statusCode())
        assertEquals(201, post("""{"repo":"octo/sample","issue":2}""").statusCode())
        assertEquals(2, count())
    }

    @Test
    @DisplayName("같은 이슈라도 scope가 다르면 함께 QUEUED가 되고, scope와 instruction을 그대로 돌려준다. 이슈 전체와는 겹쳐, 보았다고 적어야 한다")
    fun submitsScopesSeparately() {
        val auth: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"auth만 고친다."}""")
        val store: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1,"scope":"store"}""")
        assertProblem(post("""{"repo":"octo/sample","issue":1}"""), 409, "ADE-089")
        val seen: String = listOf(auth, store).joinToString(",") { "\"${json.readTree(it.body())["id"].asString()}:TASK\"" }
        val whole: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1,"acknowledged":[$seen]}""")

        assertEquals(listOf(201, 201, 201), listOf(whole, auth, store).map { it.statusCode() })
        val body: JsonNode = json.readTree(auth.body())
        assertEquals("auth", body.get("scope").asString())
        assertEquals("auth만 고친다.", body.get("instruction").asString())
        assertEquals(withAttempts(body), json.readTree(get("/tasks/${body.get("id").asString()}").body()))
        assertEquals(3, jdbcClient.sql("select count(*) from task where status = 'QUEUED'").query(Int::class.java).single())
    }

    @Test
    @DisplayName("같은 scope가 진행 중일 때 instruction이 같으면 200, 다르면 409 ADE-005다")
    fun rejectsDifferentInstruction() {
        val first: JsonNode = json.readTree(post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"가"}""").body())

        val same: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"가"}""")
        assertEquals(200, same.statusCode())
        assertEquals(first.get("id"), json.readTree(same.body()).get("id"))
        assertProblem(post("""{"repo":"octo/sample","issue":1,"scope":"auth","instruction":"나"}"""), 409, "ADE-005")
        assertProblem(post("""{"repo":"octo/sample","issue":1,"scope":"auth"}"""), 409, "ADE-005")
        assertEquals(1, count())
    }

    @Test
    @DisplayName("맡을 에이전트를 고를 수 있다. 진행 중인 작업과 에이전트가 다르면 409 ADE-012, 등록하지 않은 에이전트면 422 ADE-011이다")
    fun choosesAgent() {
        val first: JsonNode = json.readTree(post("""{"repo":"octo/sample","issue":1,"agent":"other"}""").body())
        assertEquals("other", first.get("agent").asString())

        assertEquals(first, json.readTree(post("""{"repo":"octo/sample","issue":1,"agent":"other"}""").body()))
        assertProblem(post("""{"repo":"octo/sample","issue":1}"""), 409, "ADE-012")
        assertProblem(post("""{"repo":"octo/sample","issue":2,"agent":"none"}"""), 422, "ADE-011")
        // 에이전트를 고를 수 없던 때에 접수한 작업은 기본 에이전트가 맡는다.
        jdbcClient.sql("update task set agent_name = null").update()
        assertEquals(200, post("""{"repo":"octo/sample","issue":1,"agent":"kotlin-backend"}""").statusCode())
        assertProblem(post("""{"repo":"octo/sample","issue":1,"agent":"other"}"""), 409, "ADE-012")
        assertEquals(1, count())
    }

    @Test
    @DisplayName("scope 50자와 instruction 4000자까지 받는다")
    fun acceptsLongestScopeAndInstruction() {
        val scope: String = "a".repeat(50)
        val instruction: String = "가".repeat(4000)

        val response: HttpResponse<String> = post("""{"repo":"octo/sample","issue":1,"scope":"$scope","instruction":"$instruction"}""")

        assertEquals(201, response.statusCode())
        assertEquals(instruction, json.readTree(response.body()).get("instruction").asString())
    }

    @Test
    @DisplayName("같은 scope를 동시에 접수해도 작업은 하나이고 모두 그 작업을 받는다")
    fun createsOneTaskForConcurrentSubmits() {
        val threads = 8
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        try {
            val barrier = CyclicBarrier(threads)
            val futures: List<Future<HttpResponse<String>>> = (1..threads).map {
                pool.submit(Callable {
                    barrier.await()
                    post("""{"repo":"octo/sample","issue":7,"scope":"auth"}""")
                })
            }
            val responses: List<HttpResponse<String>> = futures.map { it.get() }

            assertEquals(1, responses.count { it.statusCode() == 201 })
            assertEquals(threads - 1, responses.count { it.statusCode() == 200 })
            assertEquals(1, responses.map { json.readTree(it.body()).get("id").asString() }.toSet().size)
            assertEquals(1, count())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("실패한 작업을 다시 맡기면 200과 QUEUED가 된 같은 작업을 돌려준다. 동시에 여러 번 와도 한 번만 된다")
    fun retriesFailedTaskOnce() {
        val id: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패'").update()
        val threads = 8
        val pool: ExecutorService = Executors.newFixedThreadPool(threads)
        try {
            val barrier = CyclicBarrier(threads)
            val responses: List<HttpResponse<String>> = (1..threads).map {
                pool.submit(Callable {
                    barrier.await()
                    post("", "/tasks/$id/retry")
                })
            }.map { it.get() }

            val (retried: List<HttpResponse<String>>, rejected: List<HttpResponse<String>>) = responses.partition { it.statusCode() == 200 }
            val body: JsonNode = json.readTree(retried.single().body())
            assertEquals("$id QUEUED true", "${body.get("id").asString()} ${body.get("status").asString()} ${body.get("failureReason").isNull}")
            rejected.forEach { assertProblem(it, 409, "ADE-006") }
            assertEquals(1, count())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    @DisplayName("실패하지 않은 작업은 409 ADE-006, 같은 범위에 진행 중인 작업이 있으면 409 ADE-007, 없는 작업은 404, 설정에서 뺀 저장소는 422다")
    fun rejectsRetry() {
        fun submit(): String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        val first: String = submit()
        for (status: String in listOf("QUEUED", "RUNNING", "PUSHED", "PR_OPENED", "NO_CHANGES")) {
            jdbcClient.sql("update task set status = ?").param(status).update()
            assertProblem(post("", "/tasks/$first/retry"), 409, "ADE-006")
        }

        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '실패'").update()
        submit()
        assertProblem(post("", "/tasks/$first/retry"), 409, "ADE-007")
        assertEquals("FAILED 실패", jdbcClient.sql("select concat(status, ' ', failure_reason) from task where id = ?").param(first).query(String::class.java).single())

        assertProblem(post("", "/tasks/tsk_none/retry"), 404, "ADE-003")
        jdbcClient.sql("update task set status = 'FAILED', repo = 'octo/removed' where id = ?").param(first).update()
        assertProblem(post("", "/tasks/$first/retry"), 422, "ADE-002")
    }

    @Test
    @DisplayName("기다리는 작업을 취소하면 200과 CANCELED, 실행 중이면 202와 취소를 받은 작업을 돌려준다. push를 시작했거나 끝났으면 409 ADE-008이다")
    fun cancels() {
        val id: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        fun cancel(): String = post("", "/tasks/$id/cancel").let {
            val body: JsonNode = json.readTree(it.body())
            "${it.statusCode()} ${body.get("status").asString()} ${body.get("cancelRequested").asBoolean()}"
        }

        assertEquals("200 CANCELED false", cancel())
        assertProblem(post("", "/tasks/$id/cancel"), 409, "ADE-008")
        assertEquals(200, post("", "/tasks/$id/retry").statusCode())

        jdbcClient.sql("update task set status = 'RUNNING'").update()
        val signal: CancelSignal = cancelSignals.open(TaskId(id))
        // 두 번 눌러도 된다.
        repeat(2) { assertEquals("202 RUNNING true", cancel()) }
        assertTrue(signal.isReceived)
        // 맡은 worker가 없어도 취소를 받아 둔다. worker가 버려진 작업을 정리할 때 끝난다.
        cancelSignals.close(TaskId(id), signal)
        assertEquals("202 RUNNING true", cancel())

        jdbcClient.sql("update task set cancel_state = 'CLOSED'").update()
        assertProblem(post("", "/tasks/$id/cancel"), 409, "ADE-008")
        for (status: String in listOf("PUSHED", "PR_OPENED", "NO_CHANGES", "FAILED")) {
            jdbcClient.sql("update task set status = ?, cancel_state = 'AVAILABLE'").param(status).update()
            assertProblem(post("", "/tasks/$id/cancel"), 409, "ADE-008")
        }
        assertProblem(post("", "/tasks/tsk_none/cancel"), 404, "ADE-003")
    }

    @Test
    @DisplayName("바꿀 것이 없는지 확인하지 못한 작업을 끝난 것으로 하면 200이고, 두 번 해도 같다. 그런 작업이 아니면 409 ADE-087이다")
    fun acceptsNoChange() {
        val id: String = json.readTree(post("""{"repo":"octo/sample","issue":1}""").body()).get("id").asString()
        assertTrue(json.readTree(get("/tasks/$id").body()).get("noChange").isNull)
        for (status: String in listOf("QUEUED", "FAILED", "NO_CHANGES")) {
            jdbcClient.sql("update task set status = ?").param(status).update()
            assertProblem(post("", "/tasks/$id/accept"), 409, "ADE-092")
        }
        jdbcClient.sql("update task set no_change_result = 'EXPLAINED', no_change_note = '글로 답했다', no_change_evidence = 'a.kt'").update()
        assertEquals("EXPLAINED 글로 답했다 a.kt", json.readTree(get("/tasks/$id").body()).get("noChange").let { "${it["result"].asString()} ${it["note"].asString()} ${it["evidence"][0].asString()}" })
        repeat(2) {
            val response: HttpResponse<String> = post("", "/tasks/$id/accept")
            assertEquals("200 NO_CHANGES ACCEPTED", json.readTree(response.body()).let { "${response.statusCode()} ${it["status"].asString()} ${it["noChange"]["result"].asString()}" })
        }
        assertProblem(post("", "/tasks/tsk_none/accept"), 404, "ADE-003")
    }

    @Test
    @DisplayName("설정에 없는 저장소는 422 ADE-002로 거절하고 저장하지 않는다")
    fun rejectsRepositoryNotAllowed() {
        // 대소문자가 다른 이름도 설정에 없는 저장소다.
        for (repo: String in listOf("octo/other", "Octo/sample")) {
            val response: HttpResponse<String> = post("""{"repo":"$repo","issue":1}""")
            assertProblem(response, 422, "ADE-002")
        }
        assertEquals(0, count())
    }

    @Test
    @DisplayName("repo, issue, scope, instruction이 올바르지 않으면 400 ADE-001이다")
    fun rejectsInvalidRequest() {
        val bodies: List<String> = listOf(
            """{"issue":1}""",
            """{"repo":"octo/sample"}""",
            """{"repo":"octo","issue":1}""",
            """{"repo":"octo/sample/x","issue":1}""",
            """{"repo":"octo/sample","issue":0}""",
            """{"repo":"octo/sample","issue":-3}""",
            """{"repo":"octo/sample","issue":1,"scope":""}""",
            """{"repo":"octo/sample","issue":1,"scope":"Auth"}""",
            """{"repo":"octo/sample","issue":1,"acknowledged":["tsk_1"]}""",
            """{"repo":"octo/sample","issue":1,"scope":"${"a".repeat(51)}"}""",
            """{"repo":"octo/sample","issue":1,"instruction":" "}""",
            """{"repo":"octo/sample","issue":1,"instruction":"${"가".repeat(4001)}"}""",
        )
        for (body: String in bodies) {
            assertProblem(post(body), 400, "ADE-001")
        }
        assertEquals(0, count())
    }

    @Test
    @DisplayName("본문이 JSON이 아니면 400 ADE-900이다")
    fun rejectsBrokenBody() {
        assertProblem(post("{"), 400, "ADE-900")
    }

    @Test
    @DisplayName("본문에 모르는 이름이 있으면 400 ADE-900이고 작업을 만들지 않는다")
    fun rejectsUnknownName() {
        assertProblem(post("""{"repo":"octo/sample","issue":1,"instrution":"auth만 고친다."}"""), 400, "ADE-900")
        assertEquals(0, count())
    }

    @Test
    @DisplayName("이슈 번호를 소수로 적으면 400 ADE-900이고 작업을 만들지 않는다. 번호를 잘라 다른 이슈를 맡지 않는다")
    fun rejectsFraction() {
        listOf("1.9", "1.0", "\"1.9\"").forEach { assertProblem(post("""{"repo":"octo/sample","issue":$it}"""), 400, "ADE-900") }
        assertEquals(0, count())
    }

    @Test
    @DisplayName("없는 작업을 조회하면 404 ADE-003이다")
    fun respondsNotFoundForUnknownTask() {
        assertProblem(get("/tasks/tsk_none"), 404, "ADE-003")
    }

    private fun assertProblem(response: HttpResponse<String>, status: Int, code: String) {
        assertEquals(status, response.statusCode())
        assertEquals("application/problem+json", response.headers().firstValue("Content-Type").orElse(null))
        assertEquals(code, json.readTree(response.body()).get("code").asString())
    }

    private fun count(): Int = jdbcClient.sql("select count(*) from task").query(Int::class.java).single()

    private fun post(body: String, path: String = "/tasks"): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    // 조회의 응답은 접수의 응답에 시도를 더한 것이다.
    private fun withAttempts(body: JsonNode): JsonNode = (body.deepCopy() as ObjectNode).apply {
        putNull("waiting")
        putNull("pullRequest")
        putArray("fixes")
        putArray("attempts")
        putNull("autoMerge")
        putArray("inquiries")
        putNull("activity")
        putNull("check")
    }

    private fun get(path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )
}
