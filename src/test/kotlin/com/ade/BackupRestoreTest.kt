package com.ade

import com.ade.storage.CommandLine
import com.ade.storage.FakeAnthropic
import com.ade.storage.FakeGitHub
import java.nio.file.Path
import java.time.Duration
import kotlin.random.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir

// 켜 둔 서버를 아무 때나 백업하고, 하던 일을 모두 끝낸 뒤 그 백업으로 되돌린다. 서버, git, container, MySQL은 진짜고 agent와 GitHub는 가짜다.
// GitHub는 되돌아가지 않으므로, 같은 일을 다시 하면 PR이나 commit, 댓글이 늘어난다.
@Tag("crash")
class BackupRestoreTest(
    @param:TempDir(cleanup = CleanupMode.ON_SUCCESS) private val root: Path,
) {
    private val real = RealServer(root)
    private val gitHub: FakeGitHub = real.gitHub
    private val git: CommandLine = real.git

    // PR의 번호와 겹치지 않게 한다. 가짜 GitHub는 이슈와 PR의 댓글을 구분하지 않는다.
    private var issues = 10_000

    // 댓글로 시킨 PR의 번호.
    private val requested: MutableSet<Int> = mutableSetOf()

    @AfterEach
    fun cleanUp() = real.close()

    @Test
    @DisplayName("작업하는 중에 한 백업으로 되돌려도, agent를 다시 실행하지 않고, PR과 commit이 늘거나 바뀌지 않고, 새로 맡긴 일은 한다")
    fun doesNothingTwice() {
        gitHub.datesPullRequestComments = true
        gitHub.headOf = { git.run(real.origin, "rev-parse", it).trim() }
        gitHub.ciLog = "##[error]Process completed with exit code 1."
        // agent가 한 번 고친 commit은 CI가 실패하고, 두 번 고친 commit은 통과한다.
        gitHub.ciOf = { if (git.run(real.origin, "show", "$it:fake-claude.txt").trim().lines().size == 1) "failure" else "success" }
        real.anthropic.behavior = {
            Thread.sleep(300)
            FakeAnthropic.message("tool_use", FakeAnthropic.toolUse("t1", "submit_plan", mapOf("summary" to "없다", "questions" to emptyList<Any>(), "proposals" to emptyList<Any>())))
        }
        start()
        real.registerAgent("crash", """{"model":"some-model","resources":["crash"]}""")
        real.registerAgent("analyst", """{"executor":"SPRING_AI","model":"claude-opus-5-6","resources":["crash"],"budgetUsd":1}""")
        real.waitUntil(Duration.ofSeconds(10), "저장소를 보지 않았다") { real.rows("select repo from issue_watch").size == 1 }

        repeat(ROUNDS) { round ->
            // 앞 회차의 PR에 시킨 것은 백업보다 먼저일 수도, 나중일 수도 있다.
            requestOnPullRequests()
            repeat(RealServer.WORKERS + 2) { submit() }
            submitByComment()
            Thread.sleep(Random.nextLong(6000))
            val backup: String = real.backUp()
            println("${round + 1}/$ROUNDS: 백업할 때의 작업 ${real.rows("select status from task where active = 1 or fix_number > 0").groupingBy { it.single() }.eachCount()}")
            // 백업에 없는 것도 맡긴다.
            requestOnPullRequests()
            submitByComment()
            waitUntilSettled()
            real.commitAsPerson(gitHub.pullRequests.last()["head"].asString(), "person-$round.txt")
            real.kill(withChildren = true)
            val before: State = readState()

            real.restore(backup)
            start()
            waitUntilSettled()
            // 1초 안에 여러 번 GitHub를 읽는다.
            Thread.sleep(3000)

            assertEquals(before.branches, readState().branches)
            assertEquals(before.pullRequests, gitHub.pullRequests.size)
            assertEquals(emptyList<List<String>>(), real.rows("select a.id from task_attempt a where a.started_at > (select max(restored_at) from restoration)"))
            // 백업에 있던 작업은 모두 PR과 이어졌다.
            assertEquals(emptyList<List<String>>(), real.rows("select concat_ws('|', id, status) from task where status <> 'PR_OPENED'"))
            assertEquals(emptyList<String>(), real.containers() + real.files("tasks") + real.files("git"))
        }

        // 앞서 맡긴 적 없는 이슈에 되살린 뒤에 쓴 댓글이다.
        val opened: Int = gitHub.pullRequests.size
        submitByComment()
        waitUntilSettled()
        assertEquals(opened + 1, gitHub.pullRequests.size)
    }

    private class State(val branches: List<String>, val pullRequests: Int)

    private fun readState() = State(git.run(real.origin, "for-each-ref", "--format=%(refname) %(objectname)", "refs/heads/ade").trim().lines(), gitHub.pullRequests.size)

    private fun start() {
        real.start(mapOf("ade.default-analyst" to "analyst"))
        real.waitUntilUp()
    }

    // 맡긴 것을 모두 끝냈고, 답을 모두 달았고, 열린 PR의 CI가 모두 통과했다.
    private fun waitUntilSettled() = real.waitUntil(Duration.ofMinutes(2), "끝나지 않았다") {
        // 방금 쓴 댓글을 읽을 때까지.
        Thread.sleep(500)
        listOf(
            "select id from task where active = 1", "select id from analysis where active = 1", "select id from reply where sent_at is null",
            "select task_id from pull_request p where state = 'OPEN' and ifnull(ci_status, '-') <> 'PASSED'",
        ).all { real.rows(it).isEmpty() } && commentsAnswered()
    }

    // 맡은 것마다 맡았다는 답과 끝났다는 답이 있다.
    private fun commentsAnswered(): Boolean = gitHub.comments.filterKeys { it > 10_000 }.values.all { it.size >= 3 } && requested.all { gitHub.comments.getValue(it).size >= 2 }

    private fun submit() {
        val issue: Int = ++issues
        gitHub.issues[issue] = "할 일\n\nfake-claude: works"
        assertEquals(201, real.post("/tasks", """{"repo":"octo/sample","issue":$issue}""").statusCode())
    }

    private fun submitByComment() {
        listOf("/ade", "/ade 분석").forEach {
            val issue: Int = ++issues
            gitHub.issues[issue] = "할 일\n\nfake-claude: works"
            gitHub.comment(issue, it)
        }
    }

    // 아직 시키지 않은 PR 하나에 시킨다.
    private fun requestOnPullRequests() {
        val number: Int = (1..gitHub.pullRequests.size).firstOrNull { it !in requested && gitHub.pullRequests[it - 1]["head"].asString().removePrefix("ade/task-") in known() } ?: return
        requested += number
        gitHub.comment(number, "/ade 한 줄 더 고친다")
    }

    // 서버가 따라가는 PR의 작업. 되살린 뒤에는 백업한 뒤에 연 PR을 모른다.
    private fun known(): Set<String> = real.rows("select task_id from pull_request").map { it.single() }.toSet()

    companion object {
        private const val ROUNDS = 2
    }
}
