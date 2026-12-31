package com.ade.storage

import com.ade.domain.AdeMode
import com.ade.domain.ApprovedText
import com.ade.domain.AssignmentId
import com.ade.domain.AttemptId
import com.ade.domain.FiledIssue
import com.ade.domain.GitHubUnavailableException
import com.ade.domain.Goal
import com.ade.domain.GoalId
import com.ade.domain.GoalIssue
import com.ade.domain.GoalIssueStatus
import com.ade.domain.GoalLimits
import com.ade.domain.GoalStatus
import com.ade.domain.Issue
import com.ade.domain.IssueAssignment
import com.ade.domain.IssueDraft
import com.ade.domain.IssueLabel
import com.ade.domain.IssuePublication
import com.ade.domain.IssueSource
import com.ade.domain.MergeGrade
import com.ade.domain.ProjectId
import com.ade.domain.RepositoryRef
import com.ade.domain.RequestPolicy
import com.ade.domain.TaskId
import com.ade.domain.TaskPreparationException
import com.ade.domain.TriageCommentWriter
import com.ade.domain.TriageDecision
import com.ade.domain.TriageResult
import com.ade.domain.UserId
import com.ade.domain.rethrowIfInterrupted
import com.sun.net.httpserver.HttpServer
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.sql.SQLNonTransientConnectionException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.dao.DataAccessResourceFailureException

// GitHub 대신 이 컴퓨터에 띄운 HTTP 서버를 부른다.
class HttpIssueReaderTest {
    private val responses: MutableMap<String, Pair<Int, String>> = mutableMapOf()
    private var headers: Map<String, String> = emptyMap()
    private val authorizations: MutableList<String?> = mutableListOf()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    // 서버가 단 답. DB와 견주는 것은 ProjectWorkTest가 본다.
    private var reply: String? = null
    private val replies: ReplyRepository = mock(ReplyRepository::class.java) {
        disconnected?.let { failure -> throw failure }
        it.arguments.getOrNull(2) == reply
    }

    // 있으면 DB에 닿지 않는다.
    private var disconnected: RuntimeException? = null

    // 서버가 만든 이슈. 부르는 함수의 이름마다 돌려줄 것이다.
    private var created: Map<String, Any> = emptyMap()
    private val goals: GoalRepository = mock(GoalRepository::class.java) { call -> created[call.method.name.substringBefore('-')] }

    // 작업마다 `ade` 라벨로 승인받은 제목과 본문.
    private val approved: MutableMap<TaskId, ApprovedText> = mutableMapOf()
    private val assignments: IssueAssignmentRepository = mock(IssueAssignmentRepository::class.java) { call ->
        // Mockito에는 value class의 안쪽 값이 온다.
        approved[TaskId(call.arguments.single() as String)]?.let { IssueAssignment(AssignmentId.next(), SAMPLE, 12, Instant.EPOCH, "octo", null, it, null, null, createdAt = Instant.EPOCH) }
    }
    private var filed: FiledIssue? = null
    private val filedIssues: FiledIssueRepository = mock(FiledIssueRepository::class.java) { filed }
    private val reader = HttpIssueReader(testGitHubApi("http://127.0.0.1:${server.address.port}", token = "secret"), replies, goals, assignments, filedIssues, RequestPolicy(AdeMode.APP, operatorId = 7))

    @BeforeEach
    fun start() {
        server.createContext("/") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization")
            val (status: Int, body: String) = responses[exchange.requestURI.toString()] ?: (404 to "{}")
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.responseHeaders.add("Location", "/repos/other/repo/issues/1")
            headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    @DisplayName("댓글을 DB와 견주다 DB가 끊기면 이슈를 읽지 못한 것으로 끝내지 않는다. 기다렸다 다시 하게 그대로 던진다")
    fun passesDatabaseOutage() {
        responses["/repos/octo/sample/issues/12"] =
            200 to """{"number":12,"title":"제목","body":null,"user":{"login":"octo","id":1},"author_association":"OWNER","labels":[]}"""
        responses["$COMMENTS&page=1"] = 200 to "[${comment("댓글", "\"NONE\"")}]"
        val outage = DataAccessResourceFailureException("끊겼다", SQLNonTransientConnectionException("Communications link failure", "08S01"))
        disconnected = outage

        assertEquals(outage, assertThrows(DataAccessResourceFailureException::class.java) { reader.find(RepositoryRef("octo/sample"), 12) })
    }

    @Test
    @DisplayName("이슈와 댓글을 읽는다. 댓글은 100개씩 끝까지 읽는다")
    fun readsIssueWithAllComments() {
        responses["/repos/octo/sample/issues/12"] =
            200 to """{"number":12,"title":"제목","body":null,"user":{"login":"octo","id":1},"author_association":"OWNER","labels":[]}"""
        responses["$COMMENTS&page=1"] = 200 to (1..100).joinToString(",", "[", "]") { comment("댓글 $it", "\"NONE\"") }
        responses["$COMMENTS&page=2"] = 200 to "[${comment("마지막", "\"MEMBER\"")}]"

        reply = "댓글 7"

        val issue: Issue = reader.find(SAMPLE, 12)!!

        // GitHub App으로 단 답의 글쓴이는 권한이 없는 bot이다.
        assertEquals(listOf("댓글 7", "마지막"), issue.comments.filter { it.author.trusted }.map { it.body })
        assertEquals("제목", issue.title)
        assertEquals("", issue.body)
        assertEquals("octo 1", issue.author.let { "${it.login} ${it.id}" })
        assertEquals(101, issue.comments.size)
        assertEquals("댓글 1", issue.comments.first().body)
        assertEquals("ghost null", issue.comments.last().author.let { "${it.login} ${it.id}" })
        assertEquals(true, issue.comments.last().author.trusted)
        assertEquals(Instant.parse("2026-12-24T00:00:00Z"), issue.comments.last().createdAt)
        assertEquals(setOf<String?>("Bearer secret"), authorizations.toSet())
    }

    @Test
    @DisplayName("이슈의 번호로 읽은 것이 PR인지 알려 준다")
    fun tellsPullRequest() {
        fun json(extra: String) = 200 to """{"number":12,"title":"제목","body":null,"user":{"login":"octo","id":1},"author_association":"OWNER","labels":[]$extra}"""
        responses["$COMMENTS&page=1"] = 200 to "[]"
        responses["/repos/octo/sample/issues/12"] = json("")
        assertEquals(false, reader.find(SAMPLE, 12)?.isPullRequest)
        responses["/repos/octo/sample/issues/12"] = json(""","pull_request":{"url":"https://api.github.com/repos/octo/sample/pulls/12","merged_at":null}""")
        assertEquals(true, reader.find(SAMPLE, 12)?.isPullRequest)
    }

    @Test
    @DisplayName("저장소에 권한이 없는 사람이 쓴 이슈면 댓글을 받지 않는다")
    fun skipsCommentsOfUntrustedIssue() {
        responses["/repos/octo/sample/issues/12"] =
            200 to """{"number":12,"title":"제목","body":"본문","user":{"login":"someone","id":2},"author_association":"NONE"}"""
        responses["$COMMENTS&page=1"] = 200 to "[${comment("댓글", "\"MEMBER\"")}]"

        val issue: Issue = reader.find(SAMPLE, 12)!!

        assertEquals(false, issue.author.trusted)
        assertEquals(0, issue.comments.size)
        assertEquals(1, authorizations.size)
    }

    @Test
    @DisplayName("서버가 만든 이슈는 적어 둔 제목과 본문을 쓰고, 운영자의 댓글과 서버의 답만 넣는다")
    fun readsCreatedIssue() {
        val project = RepositoryRef("octo/sample", ProjectId("prj_1"))
        responses["/repos/octo/sample/issues/12"] =
            200 to """{"number":12,"title":"고친 제목","body":"남이 고친 본문","user":{"login":"ade[bot]","id":900},"author_association":"NONE"}"""
        val comments: List<String> = listOf(7 to "운영자", 8 to "구성원", 900 to "답").map { (id, body) ->
            """{"body":"$body","user":{"login":"user-$id","id":$id},"author_association":"${if (id == 900) "NONE" else "MEMBER"}","created_at":"2026-12-24T00:00:00Z"}"""
        }
        responses["$COMMENTS&page=1"] = 200 to "[${comments.joinToString(",")}]"
        reply = "답"

        // 적어 두지 않은 번호면 bot이 쓴 이슈일 뿐이다.
        assertFalse(reader.find(project, 12)!!.author.trusted)
        created = mapOf("findIssue" to GOAL_ISSUE, "findByIssue" to GOAL)
        // 프로젝트가 아니면 묻지 않는다.
        assertFalse(reader.find(SAMPLE, 12)!!.author.trusted)
        val issue: Issue = reader.find(project, 12)!!
        assertEquals("나눈 제목 나눈 본문 true true", "${issue.title} ${issue.body} ${issue.author.trusted} ${issue.isCreatedByServer}")
        assertEquals(listOf("운영자", "답"), issue.comments.map { it.body })
        assertTrue("남이" !in issue.trustedText() && "구성원" !in issue.trustedText())

        created = mapOf("findByIssue" to GOAL)
        assertEquals("지시의 첫 줄 지시의 첫 줄\n둘째 줄", reader.find(project, 12)!!.let { "${it.title} ${it.body}" })
        // 화면이나 작업에서 등록한 이슈도 같다. 근거까지 넣는다.
        created = emptyMap()
        filed = FiledIssue.of(ProjectId("prj_1"), IssueDraft("발견한 제목", "발견한 본문", listOf("src/A.kt:3 여기")), IssueSource.Work(TaskId("tsk_1"), AttemptId("att_1"), 7), depth = 1, Instant.EPOCH)
        assertFalse(reader.find(SAMPLE, 12)!!.author.trusted)
        val found: Issue = reader.find(project, 12)!!
        assertEquals("발견한 제목 발견한 본문\n\n## 근거\n\n- src/A.kt:3 여기 true true", "${found.title} ${found.body} ${found.author.trusted} ${found.isCreatedByServer}")
        assertEquals(listOf("운영자", "답"), found.comments.map { it.body })
        // 지운 이슈는 적어 둔 것이 있어도 없다.
        responses.remove("/repos/octo/sample/issues/12")
        assertNull(reader.find(project, 12))
    }

    @Test
    @DisplayName("`ade` 라벨로 승인받은 작업이면 승인할 때의 제목과 본문을 쓰고, 권한이 있는 사람의 댓글만 넣는다. 다른 작업이 읽을 때는 쓰지 않는다")
    fun readsApprovedIssue() {
        fun respond(association: String) {
            responses["/repos/octo/sample/issues/12"] = 200 to """{"number":12,"title":"고친 제목","body":"고친 본문","user":{"login":"someone","id":2},"author_association":"$association"}"""
        }
        val task = TaskId("tsk_approved")
        approved[task] = ApprovedText("승인한 제목", "승인한 본문")
        // 작성자의 댓글과, 이슈를 읽고 모델이 쓴 분류 결과는 승인한 뒤에 작성자가 바꿀 수 있다.
        val own: String = comment("작성자의 말", "\"COLLABORATOR\"").replace("\"user\":null", """"user":{"login":"someone","id":2}""")
        reply = TriageCommentWriter().classified(TriageResult(IssueLabel.BUG, MergeGrade.T1, TriageDecision.WORK, "고친 글을 읽고 쓴 이유", duplicateOf = null)).let { "표시\n$it" }
        responses["$COMMENTS&page=1"] = 200 to "[${comment("외부인의 말", "\"NONE\"")},${comment("구성원의 말", "\"MEMBER\"")},$own,${comment(checkNotNull(reply).replace("\n", "\\n"), "\"NONE\"")}]"
        respond("NONE")
        listOf(null, TaskId("tsk_other")).forEach { assertFalse(reader.find(SAMPLE, 12, it)!!.author.trusted) }

        // 읽기 권한만 있는 협업자의 이슈도 승인할 때의 글을 쓴다.
        listOf("NONE", "COLLABORATOR").forEach { association ->
            respond(association)
            val issue: Issue = reader.find(SAMPLE, 12, task)!!
            assertEquals("승인한 제목 승인한 본문 someone 2 true false", with(issue) { "$title $body ${author.login} ${author.id} ${author.trusted} $isCreatedByServer" })
            val text: String = issue.trustedText()
            assertTrue("승인한 본문" in text && "구성원의 말" in text && listOf("외부인의 말", "작성자의 말", "고친").none { it in text }, text)
            // 목표의 지시로는 쓸 수 없다. 운영자가 등록한 이슈가 아니다.
            assertFalse(RequestPolicy(AdeMode.APP, operatorId = 7).accepts(issue.author))
        }
        assertEquals("고친 제목 고친 본문", reader.find(SAMPLE, 12)!!.let { "${it.title} ${it.body}" })
    }

    @Test
    @DisplayName("없거나 지워졌거나 옮겨진 이슈는 null이고, 그 밖의 오류는 예외다.")
    fun distinguishesMissingFromError() {
        assertNull(reader.find(SAMPLE, 1))
        listOf(301, 410).forEach { status ->
            responses["/repos/octo/sample/issues/2"] = status to "{}"
            assertNull(reader.find(SAMPLE, 2))
        }
        listOf(401, 403).forEach { status ->
            responses["/repos/octo/sample/issues/3"] = status to "{}"
            assertEquals(TaskPreparationException::class.java, assertThrows(TaskPreparationException::class.java) { reader.find(SAMPLE, 3) }.javaClass)
        }
    }

    @Test
    @DisplayName("GitHub에 닿지 않거나 호출 한도에 걸린 것은 기다리면 풀린다고 알린다. GitHub가 알려 준 만큼 기다리게 한다")
    fun distinguishesOutage() {
        fun retryAfter(status: Int, body: String = "{}", vararg extra: Pair<String, String>): Duration? {
            responses["/repos/octo/sample/issues/3"] = status to body
            headers = extra.toMap()
            return assertThrows(GitHubUnavailableException::class.java) { reader.find(SAMPLE, 3) }.retryAfter
        }

        assertNull(retryAfter(502))
        assertNull(retryAfter(200, "<html>", "Content-Type" to "text/html"))
        assertEquals(Duration.ofSeconds(7), retryAfter(403, "{}", "Retry-After" to "7"))
        assertEquals(Duration.ofMinutes(1), retryAfter(429))
        assertEquals(Duration.ofMinutes(1), retryAfter(403, """{"message":"You have exceeded a secondary rate limit."}"""))
        val untilReset: Duration = checkNotNull(retryAfter(403, "{}", "X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to "${Instant.now().epochSecond + 600}"))
        assertTrue(untilReset in Duration.ofSeconds(590)..Duration.ofSeconds(602), "$untilReset")
        // 연결을 끊었거나 듣고 있지 않다.
        server.removeContext("/")
        server.createContext("/") { it.close() }
        assertThrows(GitHubUnavailableException::class.java) { reader.find(SAMPLE, 3) }
        server.stop(0)
        assertThrows(GitHubUnavailableException::class.java) { reader.find(SAMPLE, 3) }
    }

    @Test
    @DisplayName("응답을 기다리는 중에 서버가 멈추면 읽기 실패가 아니라 InterruptedException으로 넘어간다")
    fun keepsInterruption() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.createContext("/repos/octo/slow") {
            arrived.countDown()
            release.await()
        }
        var thrown: Throwable? = null
        val worker: Thread = thread {
            thrown = runCatching {
                try {
                    reader.find(RepositoryRef("octo/slow"), 1)
                } catch (e: Exception) {
                    rethrowIfInterrupted(e)
                }
            }.exceptionOrNull()
        }
        arrived.await()

        worker.interrupt()
        worker.join(10_000)
        release.countDown()

        assertInstanceOf(InterruptedException::class.java, thrown)
    }

    private fun comment(body: String, association: String): String =
        """{"body":"$body","user":null,"author_association":$association,"created_at":"2026-12-24T00:00:00Z"}"""

    companion object {
        private const val COMMENTS = "/repos/octo/sample/issues/12/comments?per_page=100"
        private val GOAL = Goal(
            GoalId("gol_1"), ProjectId("prj_1"), "지시의 첫 줄\n둘째 줄", "main", GoalStatus.ACTIVE, 1, GoalLimits(5, 20, BigDecimal(30)), emptyList(), IssuePublication.NONE, null, UserId("usr_1"), Instant.EPOCH, Instant.EPOCH, null,
        )
        private val GOAL_ISSUE = GoalIssue("gis_1", GOAL.id, 1, 1, "나눈 제목", "나눈 본문", emptyList(), IssuePublication.NONE, null, 0, GoalIssueStatus.OPEN, null, Instant.EPOCH)
    }
}
