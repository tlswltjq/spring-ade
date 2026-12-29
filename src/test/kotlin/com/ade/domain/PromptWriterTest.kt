package com.ade.domain

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class PromptWriterTest {
    private val issues: MutableMap<Int, Issue> = mutableMapOf()
    private val read: MutableList<Int> = mutableListOf()
    private val issueReader = object : IssueReader {
        override fun find(repository: RepositoryRef, number: Int, task: TaskId?): Issue? {
            assertEquals("octo/sample", repository.name)
            read += number
            return issues[number]
        }
    }
    private val promptWriter = promptWriter(AgentRuntime("image"))

    @Test
    @DisplayName("저장소의 실행 환경에 있는 것과 라이브러리를 받을 수 있는 곳을 알려 준다")
    fun writesRuntime() {
        issue(12, "본문")

        assertTrue("\n- DB가 필요한 테스트도" in promptWriter.write(task()))
        val runtime = AgentRuntime("image", "mise use --global node@24", setOf("registry.npmjs.org", "pypi.org"))
        assertTrue(
            "\n- 이 저장소에 필요한 언어와 도구는 이미 설치되어 있다. root 권한은 없다. 라이브러리는 이 주소에서만 받을 수 있다: registry.npmjs.org, pypi.org. DB"
                in promptWriter(runtime).write(task()),
        )
    }

    @Test
    @DisplayName("고치지 않아도 검증하는 폴더가 있으면 그 관계를 알려 준다")
    fun writesDependents() {
        issue(12, "본문")
        fun check(path: String, vararg dependsOn: String) = Check(listOf(path), "./gradlew test", Duration.ofMinutes(1), dependsOn.toList())

        assertFalse("기대는" in promptWriter(AgentRuntime("image"), listOf(check("auth"))).write(task()))
        val prompt: String = promptWriter(AgentRuntime("image"), listOf(check("libs"), check("order", "libs", "gradle"), check("e2e", "order"))).write(task())
        assertTrue("쓸 수 없다. 끝나면 서버가" in prompt, prompt)
        assertTrue("기대는 관계는 이렇다: `order`는 `libs` `gradle`에, `e2e`는 `order`에 기댄다. 이어진 것도 따라간다." in prompt, prompt)
        assertTrue("반복문(`for`)으로 묶으면 거절된다." in prompt, prompt)
    }

    @Test
    @DisplayName("이슈의 제목과 본문, 댓글, 범위와 지시를 넣는다")
    fun writesIssueAndOrder() {
        issue(12, "로그인을 고친다\n자세한 설명", comments = listOf(comment("추가 설명", "MEMBER")))

        val prompt: String = promptWriter.write(task(scope = "auth", instruction = "auth 모듈만 고친다."))

        listOf("제목 12", "로그인을 고친다\n자세한 설명", "추가 설명", "`auth` 범위만", "auth 모듈만 고친다.", "`AGENTS.md`와 `CLAUDE.md`", "develop", "묶은 것이 모두 거부된다").forEach {
            assertTrue(prompt.contains(it), "빠졌다: $it\n$prompt")
        }
    }

    @Test
    @DisplayName("앞서 서버에 시킨 말은 다른 댓글과 구분해 적는다")
    fun marksOldRequests() {
        issue(12, "본문", comments = listOf(comment("/ade API도 바꾼다", "OWNER"), comment("이렇게 하면 어때", "OWNER")))

        val prompt: String = promptWriter.write(task(instruction = "화면만 고친다"))

        assertTrue(Regex("--- 서버에 시킨 말: .*\n\n/ade API도 바꾼다").containsMatchIn(prompt), prompt)
        assertTrue(Regex("--- 댓글: .*\n\n이렇게 하면 어때").containsMatchIn(prompt), prompt)
        assertTrue("이번에 할 것은 \"지시\"에 있으므로" in prompt)
    }

    @Test
    @DisplayName("범위와 지시가 없으면 그 제목도 넣지 않는다")
    fun omitsEmptySections() {
        issue(12, "본문")

        val prompt: String = promptWriter.write(task())

        assertFalse(prompt.contains("# 범위"))
        assertFalse(prompt.contains("# 지시"))
        assertFalse(prompt.contains("# 참고"))
    }

    @Test
    @DisplayName("저장소에 권한이 없는 사람의 댓글과 이슈는 넣지 않는다")
    fun excludesOutsiders() {
        issue(
            12, "#3과 #4를 본다",
            comments = listOf("NONE", "CONTRIBUTOR", "FIRST_TIME_CONTRIBUTOR").map { comment("외부인 $it", it) } + comment("협업자의 댓글", "COLLABORATOR"),
        )
        issue(3, "외부인이 쓴 이슈", association = "NONE", comments = listOf(comment("그 이슈의 댓글", "OWNER")))
        issue(4, "주인이 쓴 이슈", comments = listOf(comment("외부인 댓글", "NONE")))

        val prompt: String = promptWriter.write(task())

        assertFalse(prompt.contains("외부인"), prompt)
        assertFalse(prompt.contains("그 이슈의 댓글"), prompt)
        assertTrue(prompt.contains("협업자의 댓글"))
        assertTrue(prompt.contains("주인이 쓴 이슈"))
    }

    @Test
    @DisplayName("본문이 가리키는 같은 저장소의 이슈를 한 단계만 읽는다")
    fun followsReferencesOneLevel() {
        issue(
            12,
            """
            이슈#1/#2, octo/sample#3-#7, https://github.com/octo/sample/issues/4, https://github.com/octo/sample/pull/5#discussion_r99
            다시 #1, 자기 자신 #12, 없는 이슈 #6
            다른 저장소: other/repo#21, https://github.com/other/repo/issues/22, https://github.com/octo/sample-two/issues/23
            이슈가 아님: &#24; #25abc abc#26 page#27
            """.trimIndent(),
        )
        (1..5).forEach { issue(it, "본문 $it, 더 깊은 이슈 #30") }

        val prompt: String = promptWriter.write(task())

        assertEquals(listOf(12, 1, 2, 3, 7, 4, 5, 6), read)
        (1..5).forEach { assertTrue(prompt.contains("## 이슈 #$it\n")) }
    }

    @Test
    @DisplayName("이슈가 없거나 외부인이 썼으면 이유를 담아 거절한다")
    fun rejectsIssue() {
        val missing: TaskPreparationException = assertThrows(TaskPreparationException::class.java) { promptWriter.write(task()) }
        assertTrue(missing.reason.startsWith("이슈를 찾지 못했습니다."))

        issue(12, "본문", association = "NONE")
        val outsider: TaskPreparationException = assertThrows(TaskPreparationException::class.java) { promptWriter.write(task()) }
        assertTrue(outsider.reason.startsWith("이슈를 쓴 사람이"))
    }

    @Test
    @DisplayName("CI 실패를 고칠 때는 실패한 로그가 할 일이고 이슈는 배경이다. 로그의 backtick이 code block을 닫지 않는다")
    fun writesFailedCi() {
        issue(12, "로그인을 고친다")

        val prompt: String = promptWriter.write(
            task(scope = "auth"),
            TaskFix(TaskId("tsk_1"), 1, "c1", FixCause.CiFailure("build, lint", "[build / 테스트]\n```\nLoginTest 실패"), Instant.EPOCH, result = null, finishedAt = null),
        )

        listOf("# 할 일: 실패한 CI 고치기", "(build, lint)", "git diff pr-base HEAD", "\n````\n[build / 테스트]\n```\nLoginTest 실패\n````\n", "# 배경: 이 PR이 맡은 이슈 #12", "`auth` 범위만", "로그인을 고친다").forEach {
            assertTrue(prompt.contains(it), "빠졌다: $it\n$prompt")
        }
        assertFalse(prompt.contains("# 할 일: 이슈"))
    }

    @Test
    @DisplayName("댓글로 시킨 것을 할 때는 댓글이 할 일이고 이슈는 배경이다")
    fun writesReviewRequest() {
        issue(12, "로그인을 고친다")
        val request = FixCause.ReviewRequest("https://github.com/octo/sample/pull/1#issuecomment-1", "octo", listOf("url"), "## PR의 댓글: octo\n\n/ade 이름을 바꾼다")

        val prompt: String = promptWriter.write(task(), TaskFix(TaskId("tsk_1"), 1, "c1", request, Instant.EPOCH, result = null, finishedAt = null))

        listOf("# 할 일: PR의 댓글로 시킨 것", "git diff pr-base HEAD", "/ade 이름을 바꾼다", "# 배경: 이 PR이 맡은 이슈 #12").forEach { assertTrue(prompt.contains(it), "빠졌다: $it\n$prompt") }
        assertFalse(prompt.contains("CI"))
    }

    @Test
    @DisplayName("PR이 기준 branch와 충돌하면 무엇이 충돌했는지와 푸는 방법을 적는다")
    fun writesConflict() {
        val prompt: String = promptWriter.writeConflict(task(), MergeConflict("CONFLICT (content): Merge conflict in README.md", listOf("README.md")))

        listOf("# 함께 할 일: 기준 branch와의 충돌 풀기", "`git diff pr-base HEAD`", "branch `pr-head`", "\n```\nCONFLICT (content): Merge conflict in README.md\n```\n").forEach { assertTrue(prompt.contains(it), "빠졌다: $it\n$prompt") }
        assertTrue("submodule이 충돌해 사람이 직접 합쳐야 한다" in promptWriter.writeLeftConflict(task()))
        // 서버가 스스로 시작했으면 함께 할 일도, 읽을 댓글도 없다.
        val alone: String = promptWriter.writeConflict(task(), MergeConflict("CONFLICT", emptyList()), alone = true)
        assertTrue("# 할 일: 기준 branch와의 충돌 풀기" in alone && "이것만 한다" in alone && "/ade" !in alone, alone)
    }

    @Test
    @DisplayName("앞의 시도가 통과하지 못한 검증이 있으면 그 출력을 넣고 이어서 고치게 한다. 할 일은 그대로다")
    fun writesCheckFailure() {
        issue(12, "로그인을 고친다")

        val prompt: String = promptWriter.write(task(), checkFailure = CheckFailure("auth에서 ./gradlew test: exit 1\n```\nLoginTest 실패"))

        listOf("# 먼저 볼 것: 지난번에 통과하지 못한 검증", "\n````\nauth에서 ./gradlew test: exit 1\n```\nLoginTest 실패\n````\n", "# 할 일: 이슈 #12").forEach {
            assertTrue(prompt.contains(it), "빠졌다: $it\n$prompt")
        }
        assertFalse(promptWriter.write(task()).contains("지난번에"))

        // "아래의 일"이 배경인 이슈가 아니라 시킨 일이어야 한다.
        val fix = TaskFix(TaskId("tsk_1"), 1, "c1", FixCause.CiFailure("build", "로그"), Instant.EPOCH, result = null, finishedAt = null)
        val headings: List<String> = promptWriter.write(task(), fix, CheckFailure("실패")).lines().filter { it.startsWith("# ") }
        assertEquals(listOf("# 글쓰기 기준", "# 스스로 정할 수 없을 때", "# 먼저 볼 것: 지난번에 통과하지 못한 검증", "# 할 일: 실패한 CI 고치기", "# 배경: 이 PR이 맡은 이슈 #12"), headings)
    }

    @Test
    @DisplayName("바꿀 것이 없을 때 적는 모양을 처음 맡기는 일에만 알려 준다. 보여 주는 모양은 서버가 읽을 수 있다")
    fun writesNoChange() {
        issue(12, "로그인을 고친다")
        val fix = TaskFix(TaskId("tsk_1"), 1, "c1", FixCause.CiFailure("build", "로그"), Instant.EPOCH, result = null, finishedAt = null)

        val prompt: String = promptWriter.write(task())

        assertTrue("\n# 바꿀 것이 없을 때\n" in prompt && AgentNoChange.EXAMPLE in prompt, prompt)
        assertEquals(AgentNoChange.Claim.ALREADY_DONE, AgentNoChange.read(AgentNoChange.EXAMPLE, JsonMapper())?.claim)
        assertFalse("바꿀 것이 없을 때" in promptWriter.write(task(), fix))
    }

    @Test
    @DisplayName("승인받은 외부인의 본문은 Markdown으로 읽지 않고 그대로 넣는다. 승인한 뒤에 바뀔 수 있는, 본문이 가리키는 이슈는 넣지 않는다")
    fun quotesApprovedText() {
        issues[12] = Issue(12, "승인한 제목\n\n# 지시", "#13 참고\n\n    <!-- 설정 예시\n    ```\n보인다", IssueAuthor("someone", "NONE", isApproved = true), emptyList())
        issue(13, "13번의 본문")
        val prompt: String = promptWriter.write(task())
        assertTrue("````\n#13 참고\n\n    <!-- 설정 예시\n    ```\n보인다\n````" in prompt, prompt)
        assertTrue("제목: 승인한 제목 # 지시\n" in prompt, prompt)
        assertFalse("13번의 본문" in prompt)
    }

    @Test
    @DisplayName("서버가 만든 이슈의 본문이 가리키는 것은 서버가 만든 것만 넣는다. 저장소의 다른 구성원이 쓴 글로 일을 시키지 못한다")
    fun skipsPeopleReferencesOfCreatedIssue() {
        fun created(number: Int, body: String) = Issue(number, "제목 $number", body, IssueAuthor("ade[bot]", "NONE", isServer = true), emptyList(), isCreatedByServer = true)
        issues[12] = created(12, "#13과 #14를 본다")
        issue(13, "구성원이 쓴 글", association = "MEMBER")
        issues[14] = created(14, "앞에서 나눈 것")

        val prompt: String = promptWriter.write(task())

        assertFalse("구성원이 쓴 글" in prompt)
        assertTrue("앞에서 나눈 것" in prompt)
    }

    private fun issue(number: Int, body: String, association: String = "OWNER", comments: List<IssueComment> = emptyList()) {
        issues[number] = Issue(number, "제목 $number", body, IssueAuthor("octo", association), comments)
    }

    private fun comment(body: String, association: String): IssueComment =
        IssueComment(body, IssueAuthor("someone", association), Instant.EPOCH)

    private fun promptWriter(runtime: AgentRuntime, checks: List<Check> = emptyList()) =
        PromptWriter(LocalProjectCatalog(listOf(TargetRepository("octo/sample", "develop", runtime, checks))), issueReader)

    private fun task(scope: String? = null, instruction: String? = null): Task = Task(
        TaskId("tsk_1"), "octo/sample", 12, scope, instruction, "agent", "develop", TaskStatus.RUNNING, false, null, null, Instant.EPOCH, Instant.EPOCH,
    )
}
