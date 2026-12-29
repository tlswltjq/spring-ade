package com.ade.api.ui

import com.ade.MySqlTestConfiguration
import com.ade.domain.ComparedChanges
import com.ade.domain.ComparedCommits
import com.ade.domain.ComparedLine
import com.ade.domain.ComparedText
import com.ade.domain.ConflictComparison
import com.ade.domain.ConflictKind
import com.ade.domain.ConflictSide
import com.ade.domain.ConflictedFile
import com.ade.domain.ConflictedRegion
import com.ade.domain.FileChange
import com.ade.domain.HiddenReason
import com.ade.domain.LandedCommit
import com.ade.domain.TaskId
import com.ade.domain.UnmergedFile
import com.ade.storage.ConflictComparisonRepository
import java.time.Instant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

// 충돌한 PR에서 무엇을 정할지 보여 주는 화면.
@Tag("db")
@Import(MySqlTestConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConflictPageTest(
    @param:LocalServerPort private val port: Int,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val repository: ConflictComparisonRepository,
) {
    private val client = PageClient(port)

    @BeforeEach
    @AfterEach
    fun clean() {
        listOf("task_attempt", "issue_request", "reply", "pull_request", "task_fix", "task_prior", "task", "issue_title").forEach { jdbcClient.sql("delete from $it").update() }
    }

    @Test
    @DisplayName("PR의 변경이 기준 branch에 이미 모두 있으면 먼저 병합된 PR과 양쪽의 글을 보여 주고 닫는 것을 추천한다")
    fun recommendsClosing() {
        insertConflicted()
        insertTask("tsk_2", "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, person_commits, opened_at, ended_at) values ('tsk_2', 8, 'MERGED', 0, utc_timestamp(6), utc_timestamp(6) - interval 3 hour)").update()
        insertTask("tsk_3", "QUEUED", issue = 3)
        jdbcClient.sql("insert into task_prior (task_id, prior_id) values ('tsk_3', 'tsk_1')").update()
        val intro: List<String> = listOf("소개다")
        save(changes(listOf(ConflictedFile("README.md", ConflictKind.BOTH_CHANGED, listOf(region(intro + "더 자세한 설명이다", emptyList(), intro)), 0, patch = null, contained = true)), contained = true))

        val page: Page = client.get("/ui/tasks/tsk_1/conflict")

        assertEquals(200, page.response.statusCode())
        assertEquals("PR을 닫을지 정해 주세요", page.line("PR을 닫"))
        assertTrue("PR이 더하거나 지운 것이 main에 이미 모두 있습니다." in page.lines, page.text)
        assertTrue("같은 이슈의 PR(#8)이 먼저 병합됐습니다." in page.lines, page.text)
        assertTrue("아직 ADE에 해결을 맡기지 않았습니다." in page.lines, page.text)
        assertTrue(page.line("main 쪽을 남기고").startsWith("main 쪽을 남기고 PR을 닫는 것을 추천합니다."))
        assertEquals("main 쪽 남기기", page.line("main 쪽 남기기"))
        assertTrue("사라지는 변경이 없습니다." in page.lines)
        assertTrue("이 PR의 병합을 기다리는 작업 1개(#3)는 시작하지 못합니다." in page.lines, page.text)
        // 양쪽의 글과, 그쪽에만 있는 줄의 표시.
        assertTrue("+ 더 자세한 설명이다" in page.html && "  소개다" in page.html)
        assertTrue("모두 main 쪽에도 있습니다." in page.lines)
        assertTrue("/ade 기준 브랜치(`main`)와의 충돌을 풀어 줘." in page.html)
        assertEquals("https://github.com/octo/sample/pull/7", page.href("open-keep"))
        assertEquals("https://github.com/octo/sample/pull/8", page.href("merged-tsk_2"))
    }

    @Test
    @DisplayName("PR에만 있는 변경이 있으면 추천하지 않고, 닫으면 무엇이 사라지는지와 지켜 달라고 쓸 초안을 보여 준다. 저장소의 HTML은 글자로만 보인다")
    fun listsWhatIsLost() {
        insertConflicted()
        save(
            changes(
                listOf(
                    ConflictedFile("a.txt", ConflictKind.BOTH_CHANGED, listOf(region(listOf("<b>main</b>", "```"), listOf("old"), listOf("<script>alert(1)</script>"))), 0, patch = null, contained = false),
                    ConflictedFile("b.txt", ConflictKind.DELETED_IN_BASE, emptyList(), 0, ComparedText(listOf(ComparedLine("-1", true), ComparedLine("+2", true)), omittedLines = 30), contained = false),
                    ConflictedFile("c.png", ConflictKind.BOTH_CHANGED, emptyList(), 0, patch = null, contained = false, HiddenReason.BINARY),
                ),
                others = listOf(UnmergedFile("docs/new.md", null, FileChange.ADDED, ComparedText(listOf(ComparedLine("+새 글", true))))),
            ),
        )

        val page: Page = client.get("/ui/tasks/tsk_1/conflict")

        assertEquals("충돌을 어떻게 풀지 정해 주세요", page.line("충돌을 어떻게"))
        assertFalse("추천합니다" in page.text)
        assertEquals(
            listOf("a.txt: PR에만 있는 줄 1개", "b.txt: PR이 고친 내용. 파일은 main에서 지워진 채로 남습니다", "c.png: PR의 변경", "docs/new.md: PR이 더한 파일"),
            page.lines.filter { Regex("^(a.txt|b.txt|c.png|docs/new.md): .*").matches(it) },
        )
        assertTrue("PR에만 있는 변경이 파일 4개에 남아 있습니다." in page.lines, page.text)
        assertFalse("<script>alert" in page.html)
        assertTrue("+ <script>alert(1)</script>" in page.text)
        assertTrue("30줄을 더 넣지 않았습니다. GitHub에서 확인해 주세요." in page.lines)
        assertTrue("글이 아닌 파일이라 내용을 보여 줄 수 없습니다. GitHub에서 확인해 주세요." in page.lines)
        // 옮겨 적은 글의 backtick이 초안의 code block을 닫지 않는다.
        assertTrue("````\n&lt;b&gt;main&lt;/b&gt;\n```\n````" in page.html, page.html.substringAfter("id=\"draft\"").substringBefore("</pre>"))
        assertTrue("이 PR에만 있는 다른 파일의 변경은 그대로 둬: `docs/new.md`" in page.html)
        assertEquals("https://github.com/octo/sample/pull/5", page.href("landed-$BASE"))
    }

    @Test
    @DisplayName("이름을 바꾼 파일은 양쪽에 있는 이름으로 열고 사라질 것에 넣는다. 비교하지 않은 파일은 사라진다고 단정하지 않되 숨기지 않는다")
    fun followsRename() {
        insertConflicted()
        val renamed = ConflictedFile("new.md", ConflictKind.BOTH_CHANGED, listOf(region(listOf("글", "더"), listOf("옛"), listOf("글"))), 0, patch = null, contained = false, previousPath = "old.md", renamedBy = ConflictSide.PULL_REQUEST)
        save(ComparedChanges("c".repeat(40), listOf(renamed), omittedConflicts = 5, emptyList(), 0, emptyList(), moreLanded = false, contained = false))

        val page: Page = client.get("/ui/tasks/tsk_1/conflict")

        assertEquals("https://github.com/octo/sample/blob/$BASE/old.md", page.href("file-1-base"))
        assertEquals("https://github.com/octo/sample/blob/$HEAD/new.md", page.href("file-1-head"))
        assertTrue("new.md: 바꾼 이름(전의 이름 old.md)" in page.lines, page.text)
        assertTrue("PR에만 있는 변경이 파일 1개에 남아 있습니다." in page.lines, page.text)
        assertTrue("비교하지 않은 충돌 파일 5개에도 PR에만 있는 변경이 있을 수 있습니다" in page.lines, page.text)
        assertTrue("PR에서 `old.md`의 이름을 바꾼 것도 남겨 줘." in page.html)
    }

    @Test
    @DisplayName("PR의 commit이 바뀌었으면 전에 견준 글과 추천을 쓰지 않고, 견주지 못했으면 까닭을 말한다")
    fun ignoresOldComparison() {
        insertConflicted()
        val file = ConflictedFile("README.md", ConflictKind.BOTH_CHANGED, listOf(region(listOf("옛 글"), emptyList(), emptyList())), 0, patch = null, contained = true)
        assertTrue("아직 양쪽을 비교하지 않았습니다." in client.get("/ui/tasks/tsk_1/conflict").text)
        save(changes(listOf(file), contained = true))
        assertTrue("옛 글" in client.get("/ui/tasks/tsk_1/conflict").html)

        jdbcClient.sql("update pull_request set head_commit = ?").param("b".repeat(40)).update()
        val moved: Page = client.get("/ui/tasks/tsk_1/conflict")
        assertFalse("옛 글" in moved.html || "추천합니다" in moved.text)
        assertTrue("PR의 커밋이 바뀌어 전에 비교한 것은 쓰지 않습니다. 새로 비교하면 여기에 나옵니다." in moved.lines, moved.text)
        assertTrue("PR에만 있는 변경은 사라집니다. 무엇인지는 비교하지 못해 알 수 없으니 PR에서 확인해 주세요." in moved.lines)

        repository.save(ConflictComparison(TaskId("tsk_1"), ComparedCommits(BASE, "b".repeat(40)), changes = null, "두 브랜치에 공통 조상이 없습니다.", failures = 3, Instant.now(), Instant.now()))
        assertTrue("양쪽을 비교하지 못했습니다. 두 브랜치에 공통 조상이 없습니다. PR이나 기준 브랜치(main)가 바뀌면 다시 비교합니다." in client.get("/ui/tasks/tsk_1/conflict").lines)
    }

    @Test
    @DisplayName("오래 확인하지 못했으면 추천하지 않는다. ADE가 고치는 중이거나 충돌이 없으면 고르게 하지 않는다")
    fun followsState() {
        insertConflicted()
        val file = ConflictedFile("README.md", ConflictKind.BOTH_CHANGED, listOf(region(listOf("a"), emptyList(), emptyList())), 0, patch = null, contained = true)
        save(changes(listOf(file), contained = true), checkedAt = Instant.now().minusSeconds(3600))
        val stale: Page = client.get("/ui/tasks/tsk_1/conflict")
        assertFalse("추천합니다" in stale.text)
        assertTrue("1시간 전에 마지막으로 확인했습니다. 그 뒤에 main에 새 커밋이 들어왔을 수 있습니다." in stale.lines, stale.text)

        jdbcClient.sql("update task set status = 'RUNNING', fix_number = 1").update()
        jdbcClient.sql("insert into task_fix (task_id, fix_number, kind, head_commit, created_at) values ('tsk_1', 1, 'CONFLICT', ?, utc_timestamp(6))").param(HEAD).update()
        val working: Page = client.get("/ui/tasks/tsk_1/conflict")
        assertEquals("ADE가 이 PR을 고치고 있습니다", working.line("ADE가 이 PR"))
        assertFalse("main 쪽 남기기" in working.text)

        jdbcClient.sql("update task set status = 'FAILED', failure_reason = '표시가 남았습니다.\n상세'").update()
        assertTrue("ADE가 마지막으로 한 일(충돌 해결)이 실패했습니다: 표시가 남았습니다." in client.get("/ui/tasks/tsk_1/conflict").lines)

        jdbcClient.sql("update pull_request set conflicted = false").update()
        val solved: Page = client.get("/ui/tasks/tsk_1/conflict")
        assertEquals("지금은 충돌하지 않습니다", solved.line("지금은"))
        assertFalse("README.md" in solved.html || "main 쪽 남기기" in solved.text)
    }

    @Test
    @DisplayName("화면을 열어도 아무것도 바뀌지 않는다. 없는 작업은 작업 상세와 똑같이 답한다")
    fun onlyReads() {
        insertConflicted()
        fun rows(): List<String> = listOf("task", "pull_request", "conflict_comparison", "task_fix", "reply", "task_attempt").map { table -> "$table ${jdbcClient.sql("checksum table $table").query { row, _ -> row.getString(2) }.single()}" }
        val before: List<String> = rows()

        repeat(2) { assertEquals(200, client.get("/ui/tasks/tsk_1/conflict").response.statusCode()) }
        assertEquals(before, rows())
        // 비교는 버튼이 아니라 link만 있다.
        assertFalse("<form" in client.get("/ui/tasks/tsk_1/conflict").html.substringAfter("<main"))

        val missing: List<Page> = listOf("/ui/tasks/tsk_9", "/ui/tasks/tsk_9/conflict").map { client.get(it) }
        assertEquals(listOf(404, 404), missing.map { it.response.statusCode() })
        assertEquals(missing[0].text, missing[1].text)
    }

    private fun insertConflicted() {
        insertTask("tsk_1", "PR_OPENED")
        jdbcClient.sql("insert into pull_request (task_id, pr_number, state, head_commit, conflicted, person_commits, opened_at) values ('tsk_1', 7, 'OPEN', ?, true, 0, utc_timestamp(6))").param(HEAD).update()
    }

    private fun insertTask(id: String, status: String, issue: Int = 1) {
        jdbcClient.sql("insert into task (id, repo, issue_number, base_branch, status, created_at, updated_at) values (?, 'octo/sample', ?, 'main', ?, utc_timestamp(6), utc_timestamp(6))").params(id, issue, status).update()
    }

    private fun save(changes: ComparedChanges, checkedAt: Instant = Instant.now()) =
        repository.save(ConflictComparison(TaskId("tsk_1"), ComparedCommits(BASE, HEAD), changes, failure = null, failures = 0, checkedAt, checkedAt))

    private fun changes(conflicts: List<ConflictedFile>, others: List<UnmergedFile> = emptyList(), contained: Boolean = false) =
        ComparedChanges("c".repeat(40), conflicts, 0, others, 0, listOf(LandedCommit(BASE, "소개를 넣는다", 5, Instant.now(), listOf("README.md"))), moreLanded = false, contained)

    private fun region(base: List<String>, ancestor: List<String>, head: List<String>): ConflictedRegion = ConflictedRegion.of(base, ancestor, head) { ComparedText(it) }

    companion object {
        private val HEAD: String = "a".repeat(40)
        private val BASE: String = "d".repeat(40)
    }
}
