package com.ade.domain

import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class PullRequestWriterTest {
    private val writer = PullRequestWriter()

    @Test
    @DisplayName("이슈 번호, 검증, 모델과 token, agent의 마지막 응답을 적는다")
    fun writesBody() {
        val usage = AgentUsage(listOf(ModelUsage("big", 200, 40, 60, 14, BigDecimal.ONE), ModelUsage("small", 10, 2, 0, 0, null)), complete = false)
        val task: Task = task(scope = "auth")

        assertEquals(
            """
            이슈 #12의 `auth` 범위에 대한 PR입니다. 이 PR을 병합해도 이슈는 자동으로 닫히지 않습니다.

            ### 자동 검증

            ADE 서버가 다음 명령을 실행했고 모두 통과했습니다.

            - `auth`: `./gradlew unitTest`

            <details>
            <summary>실행 정보</summary>

            - 작업: `tsk_1`
            - 에이전트: backend 버전 2 (`big`)
            - 토큰(`big`): 입력 200, 출력 40, 캐시 읽기 60, 캐시 쓰기 14
            - 토큰(`small`): 입력 10, 출력 2, 캐시 읽기 0, 캐시 쓰기 0
            - 일부 사용량이 집계되지 않아 실제 토큰은 더 많을 수 있습니다.

            </details>

            ---

            작업한 에이전트가 작성한 설명입니다.

            고쳤다
            """.trimIndent(),
            writer.body(history(task, "고쳤다", usage, listOf(PassedCheck("auth", "./gradlew unitTest")))),
        )
    }

    @Test
    @DisplayName("제목은 이슈의 제목과 번호다. 모르면 번호만 적고, 길면 줄인다")
    fun writesTitle() {
        assertEquals("로그인 화면을 고친다 (이슈 #12)", writer.title(task(), "로그인  화면을\t고친다 "))
        assertEquals("로그인 화면을 고친다 (이슈 #12 auth)", writer.title(task(scope = "auth"), "로그인 화면을 고친다"))
        assertEquals(listOf("이슈 #12 작업", "이슈 #12 auth 작업"), listOf(writer.title(task(), null), writer.title(task(scope = "auth"), " ")))
        assertEquals("가".repeat(99) + "… (이슈 #12)", writer.title(task(), "가".repeat(99) + "😀".repeat(10)))
        assertEquals("로그인 화면을 고친다 (이슈 #12) (#34)", writer.mergeTitle(task(), "로그인 화면을 고친다", 34))
        assertEquals("롤백: 로그인 화면을 고친다 (이슈 #12) (#34)", writer.revertTitle(task(), "로그인 화면을 고친다", 34))
    }

    @Test
    @DisplayName("이슈의 제목에 든 말이 다른 이슈를 닫거나, CI를 건너뛰거나, 사용자를 부르지 않는다")
    fun writesSafeTitle() {
        assertEquals("#7 다시 고친다 (이슈 #12)", writer.title(task(), "Fixes #7 다시 고친다"))
        assertEquals("Login quick fix (이슈 #12)", writer.title(task(), "Login quick fix"))
        listOf("[skip ci]", "[skip  ci]", "[skip\nci]", "[skip\u00A0ci]").forEach { assertFalse("[skip ci]" in writer.title(task(), "$it 문서를 고친다"), it) }
        assertEquals("가 나 (이슈 #12)", writer.title(task(), "\u3000가\u0000나 "))
        assertFalse("@T" in writer.title(task(), "`@Transactional`을 옮긴다"))
    }

    @Test
    @DisplayName("검증에 실패해 이어서 고쳤으면 몇 번인지 적는다")
    fun writesRepairs() {
        val attempts: List<AttemptRecord> = listOf("auth에서 실패", "auth에서 또 실패", null).flatMap { history(task(), "고쳤다", usage = null, checkFailure = it).attempts }

        assertTrue("\n- 검증에 실패해 2번 수정했습니다." in writer.body(TaskHistory(task(), attempts)))
        assertFalse("번 수정했습니다" in writer.body(history(task(), "고쳤다", usage = null)))
    }

    @Test
    @DisplayName("검증이나 token, 응답이 없으면 없다고 적는다")
    fun writesMissing() {
        val body: String = writer.body(history(task(), null, usage = null))

        listOf("이슈 #12에 대한 PR입니다", "실행한 검증이 없습니다", "토큰: 사용량을 확인하지 못했습니다.", "(없음)").forEach { assertTrue(it in body, "$it\n$body") }
    }

    @Test
    @DisplayName("이슈 전체를 맡은 라벨 작업의 PR에만 이슈를 닫는 말을 넣는다. 에이전트가 쓴 글의 것은 그대로 지운다")
    fun closesIssue() {
        val history: TaskHistory = history(task(), "고쳤다. Fixes #13", usage = null)
        val closing: String = writer.body(history, closesIssue = true)
        assertTrue(closing.startsWith("이슈 #12에 대한 PR입니다. 이 PR을 병합하면 이슈도 닫힙니다.\n\nCloses #12\n\n### 자동 검증"), closing)
        assertTrue("고쳤다. #13" in closing, closing)
        val open: String = writer.body(history)
        assertTrue(open.startsWith("이슈 #12에 대한 PR입니다. 이 PR을 병합해도 이슈는 자동으로 닫히지 않습니다.\n\n### 자동 검증") && "Closes" !in open, open)
    }

    @Test
    @DisplayName("라벨로 맡긴 작업이면 다시 요청하는 방법으로 댓글 대신 라벨을 안내한다")
    fun guidesToLabelAgain() {
        fun report(status: TaskStatus, isShared: Boolean = false, reason: String? = null, noChange: NoChange? = null): String =
            writer.taskReport(task().movedTo(status, reason, null, Instant.EPOCH, noChange = noChange), "답", isShared, isAssigned = true)

        val again = "이슈에 `ade` 라벨을 다시 붙여 주세요. 이미 붙어 있으면 뗐다가 다시 붙이면 됩니다. 이슈가 열려 있고 담당자가 없어야 하며, ADE의 '이슈 자동 처리'가 켜져 있어야 합니다."
        assertEquals("작업을 취소했습니다. 다시 요청하려면 $again", report(TaskStatus.CANCELED))
        assertTrue(report(TaskStatus.FAILED, reason = "이유").startsWith("작업을 완료하지 못했습니다. 다시 요청하려면 $again\n\n"))
        val reports: List<String> = listOf(
            report(TaskStatus.CANCELED, isShared = true), report(TaskStatus.FAILED, reason = RestorationSettler.UNKNOWN),
            report(TaskStatus.NO_CHANGES, noChange = NoChange(NoChangeResult.UNCONFIRMED, "서버가 본 것")),
        )
        reports.forEach { assertTrue(again in it && "/ade" !in it, it) }
        assertTrue("그 작업이 끝난 뒤" in reports.first(), reports.first())
    }

    @Test
    @DisplayName("바꿀 것이 없었으면 확인한 만큼만 말하고, 확인하지 못했으면 이어 가는 법을 적는다. 전에 끝난 것은 전처럼 답한다")
    fun reportsNoChange() {
        val response = "이미 있다\n\n${AgentNoChange.EXAMPLE}"
        fun report(result: NoChangeResult?, isShared: Boolean = false): String =
            writer.taskReport(task().movedTo(TaskStatus.NO_CHANGES, null, null, Instant.EPOCH, noChange = result?.let { NoChange(it, "서버가 본 것", evidence = listOf("a.kt:1 있다")) }), response, isShared)

        mapOf(
            NoChangeResult.CONFIRMED to "해당 파일의 검증 명령도 통과했습니다",
            NoChangeResult.UNCHECKED to "동작을 확인하지는 못했습니다",
            NoChangeResult.EXPLAINED to "답변이 맞는지는 직접 확인해 주세요",
            NoChangeResult.UNCONFIRMED to "정말 변경할 내용이 없는지 확인하지 못했습니다",
        ).forEach { (result, said) ->
            val report: String = report(result)
            assertTrue(said in report && "서버가 본 것" in report && "- a.kt:1 있다" in report && "이미 있다" in report, report)
            assertEquals(!result.opensFollowers, "완료로 처리" in report, report)
            assertFalse(AgentNoChange.FENCE in report, report)
        }
        assertTrue("이슈의 요구 사항을 모두 충족하는지는 서버가 확인하지 않았습니다" in report(NoChangeResult.CONFIRMED))
        // 이 이슈에 다른 일이 남아 있으면 /ade만으로는 다시 맡지 않는다.
        assertTrue("#${task().issueNumber}에 `/ade`로 시작하는 댓글" in report(NoChangeResult.UNCONFIRMED))
        assertTrue("#${task().issueNumber}에 첫 줄이 `/ade 별도 작업`인 댓글" in report(NoChangeResult.UNCONFIRMED, isShared = true))
        assertTrue(report(null).startsWith("확인한 결과 변경할 내용이 없었습니다."), report(null))
    }

    @Test
    @DisplayName("에이전트가 적은 이유이 응답의 다른 곳에 없으면 따로 적는다. 댓글이 너무 길면 응답을 자른다")
    fun reportsNoChangeReason() {
        fun report(response: String, reason: String, note: String = "서버가 본 것", evidence: List<String> = emptyList()): String =
            writer.taskReport(task().movedTo(TaskStatus.NO_CHANGES, null, null, Instant.EPOCH, noChange = NoChange(NoChangeResult.UNCHECKED, note, reason, evidence)), response, isShared = false)

        val only: String = report(AgentNoChange.EXAMPLE, "@octo가 `Login`에\n이미 넣었다. Fixes #12")
        assertTrue(only.endsWith("\n\n에이전트가 설명한 이유: @\u200Bocto가 Login 에 이미 넣었다. #12"), only)
        assertTrue(report("보았다\n\n${AgentNoChange.EXAMPLE}", "이미 있다").endsWith("에이전트가 설명한 이유: 이미 있다\n\n보았다"))
        assertFalse("설명한 이유" in report("이미 있다\n\n${AgentNoChange.EXAMPLE}", "이미 있다"))

        val long: String = report("나".repeat(60_000), "@a ".repeat(1300) + "끝", "가".repeat(10_000), (1..10).map { "README.md:$it " + "@a ".repeat(160) })
        assertTrue(Reply.of(RepositoryRef("octo/sample"), 12, long, Instant.EPOCH).markedBody.length < 65_536)
        listOf("가".repeat(10_000), "- README.md:10 ", " 끝\n\n나", "(내용이 길어 이후는 생략했습니다)").forEach { assertTrue(it in long, it) }
    }

    @Test
    @DisplayName("파일을 고쳤으면 바꿀 것이 없다고 적은 모양은 PR 본문에 넣지 않는다")
    fun removesNoChangeFromBody() {
        val body: String = writer.body(history(task(), "고쳤다\n\n${AgentNoChange.EXAMPLE}", usage = null))

        assertTrue("고쳤다" in body)
        assertFalse(AgentNoChange.FENCE in body, body)
    }

    @Test
    @DisplayName("이슈를 닫는 단어를 이슈 번호 앞에서 지운다. 나머지 글은 그대로 둔다")
    fun removesClosingKeywords() {
        mapOf(
            "Fixes #12" to "#12",
            "이 변경은 closes: #12, resolved octo/sample#3을 처리한다" to "이 변경은 #12, octo/sample#3을 처리한다",
            "**Fixes** #12\nCLOSE **#12**" to "#12\n**#12**",
            "**Fixes:** GH-12" to "GH-12",
            "Fix https://github.com/octo/sample/issues/12" to "https://github.com/octo/sample/issues/12",
            "fixed [#12](https://example.com)" to "[#12](https://example.com)",
            "Fixes the bug in #12, prefix #12, 12 fixes" to "Fixes the bug in #12, prefix #12, 12 fixes",
            "fix: closes #12, fix: **fixes** #13" to "#12, #13",
            "fix: **closes #12**, fix: (closes #13)" to "**#12**, (#13)",
            "fence는 ``` 로 연다.\n\nFixes #12" to "fence는 ``` 로 연다.\n\n#12",
            "```\nval s = \"```\"\n```\ncloses #12" to "```\nval s = \"```\"\n```\n#12",
        ).forEach { (response, expected) -> assertEquals(expected, quoted(response)) }
    }

    @Test
    @DisplayName("annotation의 이름이 GitHub 사용자를 부르지 않게 한다. 너무 길면 자른다")
    fun neutralizesMentionsAndCuts() {
        assertEquals("@\u200BService와 `@Transactional`, a@b.com", quoted("@Service와 `@Transactional`, a@b.com"))
        assertEquals("```\n@Test \"```\"\n```\n@\u200BTest", quoted("```\n@Test \"```\"\n```\n@Test"))
        // 목록 안에서 연 code block은 그 항목과 함께 끝난다. 닫지 않았으면 뒤의 글을 code로 보지 않는다.
        assertEquals("1. 하나\n\n   ```\n   열기만 했다\n\n@\u200Bocto", quoted("1. 하나\n\n   ```\n   열기만 했다\n\n@octo"))
        assertEquals("```a``` x\n@\u200BService", quoted("```a``` x\n@Service"))
        assertTrue(quoted("가".repeat(70_000)).length < 60_000)
        // 글자 하나의 가운데를 자르면 GitHub에 보낼 수 없는 글이 된다.
        listOf("", "a").forEach { assertTrue(isWellFormed(quoted(it + "😀".repeat(30_000)))) }
    }

    @Test
    @DisplayName("PR을 넘기며 최종 결정권자가 할 수 있는 것만 안내한다. 이미 한 Approve를 받지 않았으면 이유를 적는다")
    fun guidesApproval() {
        fun approval(isCurrent: Boolean) = MergeApproval(
            Remark("https://github.com/octo/sample/pull/7#pullrequestreview-1", IssueAuthor("boss", "OWNER"), "", Instant.EPOCH, review = SubmittedReview(ReviewState.APPROVED, "a".repeat(40))),
            isCurrent, isRecorded = false, notices = emptyList(), compare = { true },
        )
        assertEquals(
            "현재 코드를 그대로 병합하려면 `boss`가 이 PR에 Approve 리뷰를 남겨 주세요. ADE가 이어서 병합합니다. 수정이 필요하면 Request changes 리뷰에 내용을 적어 주세요. ADE가 수정합니다.",
            writer.approvalGuide("boss", author = "ade[bot]", mayRequest = true),
        )
        assertTrue("ADE의 운영자가 `/ade`로" in writer.approvalGuide("boss", author = "ade[bot]", mayRequest = false))
        assertTrue(writer.approvalGuide("Boss", author = "boss", mayRequest = true).let { "직접 병합해 주세요" in it && "`/ade`로" in it && "Request changes" !in it })
        assertTrue(writer.approvalGuide("boss", null, true, approval(isCurrent = true)).startsWith("boss의 [Approve](https://github.com/octo/sample/pull/7#pullrequestreview-1)는 이 내용을 알리기 전에"))
        assertTrue("이전 커밋(aaaaaaa)에 남긴 것이라" in writer.approvalGuide("boss", null, true, approval(isCurrent = false)))
    }

    @Test
    @DisplayName("리뷰하지 못한 채 Approve로 병합한 commit에는 리뷰한 에이전트를 적지 않는다")
    fun writesMergeMessage() {
        val approval = Inquiry(InquiryId(3), InquirySubject.OfTask(TaskId("tsk_1")), attemptId = null, RepositoryRef("octo/sample"), 7, InquiryContent.of("병합할까요?"), InquiryStatus.ANSWERED, answer = null, askedAt = Instant.EPOCH, decider = "boss")
        assertEquals("ADE가 최종 결정권자의 승인을 받아 병합했습니다.\n\n작업: tsk_1\n병합 승인자: boss (Q3)", writer.mergeMessage(task(), reviewer = null, approval))
        assertTrue("리뷰: reviewer" in writer.mergeMessage(task(), "reviewer", approval))
    }

    @Test
    @DisplayName("고친 commit의 메시지에 agent의 응답을 넣되, 병합할 때 이슈를 닫는 단어는 지운다")
    fun writesFixMessage() {
        fun message(response: String?): String = writer.fixMessage(history(task(), response, usage = null), fix(FixCause.CiFailure("build", "log")), merged = false)

        assertEquals("CI 실패 수정 (이슈 #12)\n\nnull을 막았다. #12", message("null을 막았다. Fixes #12"))
        assertEquals("CI 실패 수정 (이슈 #12)\n\n(없음)", message(null))
        // 이 표시가 commit 메시지에 있으면 GitHub가 CI를 돌리지 않는다.
        assertEquals("CI 실패 수정 (이슈 #12)\n\n[\u200Bskip ci]를 뺐다. s\u200Bkip-checks: true", message("[skip ci]를 뺐다. skip-checks: true"))
        assertTrue(message("😀".repeat(30_000)).length < 6_000)
        assertTrue(isWellFormed(message("a" + "😀".repeat(30_000))))
    }

    @Test
    @DisplayName("고치기가 어떻게 끝났는지 쓴다. 이유는 code block에 넣고, agent의 응답은 PR 본문처럼 다듬는다")
    fun writesFixReport() {
        val ci: TaskFix = fix(FixCause.CiFailure("build, lint", "log"))
        val review: TaskFix = fix(FixCause.ReviewRequest("https://github.com/o/n/pull/1#issuecomment-1", "octo", listOf("url"), "/ade 고친다"))

        assertEquals("[댓글](https://github.com/o/n/pull/1#issuecomment-1)로 요청한 작업을 처리하고 커밋을 추가했습니다.\n\n@\u200Bocto #12", writer.fixReport(review, FixResult.PUSHED, "@octo Fixes #12"))
        assertEquals("CI 실패(build, lint)를 확인했습니다. 코드는 변경하지 않았습니다.\n\n(없음)", writer.fixReport(ci, FixResult.NO_CHANGES, null))
        assertTrue(writer.fixFailure(ci, "exit 1\n```").endsWith("\n\n````\nexit 1\n```\n````"))
        assertTrue(writer.fixCancellation(review).startsWith("[댓글](https://github.com/o/n/pull/1#issuecomment-1)로 요청한 작업을 취소했습니다."))
        assertEquals("댓글 요청 사항 반영 (이슈 #12)\n\n바꿨다", writer.fixMessage(history(task(), "바꿨다", usage = null), review, merged = false))
        assertEquals("기준 브랜치(main) 병합 및 댓글 요청 사항 반영 (이슈 #12)\n\n바꿨다", writer.fixMessage(history(task(), "바꿨다", usage = null), review, merged = true))
    }

    @Test
    @DisplayName("검증을 하나도 실행하지 않았으면 왜인지, 파일이 있는지만 봤으면 그렇다고 적는다")
    fun writesWhyNothingRan() {
        fun checksOf(skip: CheckSkip?, checks: List<CheckRecord> = emptyList(), passed: List<PassedCheck> = emptyList()): String =
            writer.body(history(task(), "고쳤다", usage = null, passed, verification = Verification(Instant.EPOCH, 2, skip, checks))).substringAfter("### 자동 검증\n\n").substringBefore("\n\n<details>")

        assertEquals("실행한 검증이 없습니다. 저장소 설정에 검증 명령이 등록되어 있지 않습니다.", checksOf(CheckSkip.NONE_CONFIGURED))
        assertEquals("실행한 검증이 없습니다. 변경된 파일 2개에 해당하는 검증 명령이 저장소 설정에 없습니다.", checksOf(CheckSkip.NO_MATCH))
        assertEquals("실행한 검증이 없습니다. 검증을 실행할 폴더가 삭제됐습니다.", checksOf(null, listOf(CheckRecord("auth", "make", CheckOutcome.SKIPPED))))
        assertEquals(
            "ADE 서버가 다음 명령을 실행했고 모두 통과했습니다.\n\n- `.`: `test -f README.md`\n\n파일이 있는지만 확인하는 명령입니다. 코드를 실행해 검증하지는 않았습니다.",
            checksOf(null, passed = listOf(PassedCheck(".", "test -f README.md"))),
        )
    }

    private fun fix(cause: FixCause) = TaskFix(TaskId("tsk_1"), 1, "c1", cause, Instant.EPOCH, result = null, finishedAt = null)

    private fun quoted(response: String): String =
        writer.body(history(task(), response, usage = null)).substringAfter("작업한 에이전트가 작성한 설명입니다.\n\n")

    private fun task(scope: String? = null) =
        Task(TaskId("tsk_1"), "octo/sample", 12, scope, null, "agent", "main", TaskStatus.PUSHED, false, null, null, Instant.EPOCH, Instant.EPOCH)

    private fun history(task: Task, response: String?, usage: AgentUsage?, checks: List<PassedCheck> = emptyList(), checkFailure: String? = null, verification: Verification? = null) = TaskHistory(
        task,
        listOf(
            AttemptRecord(
                AttemptId("att_1"), 1, AttemptStatus.SUCCEEDED, "backend", 2, AgentExecutor.CLAUDE_CLI, "big", "r", "이유", BillingType.API_KEY,
                null, null, null, Instant.EPOCH, Instant.EPOCH, null, response, usage, emptyList(), checks, rejected = checkFailure != null, checkFailure, verification = verification,
            ),
        ),
    )
}
