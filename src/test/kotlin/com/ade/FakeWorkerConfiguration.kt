package com.ade

import com.ade.domain.AgentContainers
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.ChangePublisher
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.CheckRunner
import com.ade.domain.Issue
import com.ade.domain.IssueAuthor
import com.ade.domain.IssueReader
import com.ade.domain.Task
import com.ade.domain.TaskAttempt
import com.ade.domain.Workspace
import com.ade.domain.WorkspaceManager
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

// worker를 켠 서버를 agent, git, Docker, GitHub 없이 띄운다. 테스트마다 할 일을 바꿔 끼운다.
@TestConfiguration(proxyBeanMethods = false)
class FakeWorkerConfiguration {
    @Bean
    @Primary
    fun agentRunner(): FakeAgentRunner = FakeAgentRunner()

    @Bean
    fun changePublisher(): FakeChangePublisher = FakeChangePublisher()

    @Bean
    @Primary
    fun fakeIssueReader(): FakeIssueReader = FakeIssueReader()

    @Bean
    @Primary
    fun fakeWorkspaceManager(): FakeWorkspaceManager = FakeWorkspaceManager()

    @Bean
    @Primary
    fun fakeCheckRunner(): FakeCheckRunner = FakeCheckRunner()

    @Bean
    @Primary
    fun fakeAgentContainers(): AgentContainers = object : AgentContainers {
        override fun verifyEnvironment() {}

        override fun removeAll(): Int = 0
    }
}

class FakeAgentRunner : AgentRunner {
    // 실행한 작업의 id. 실행한 차례대로다.
    val ran: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var behavior: (AgentJob) -> AgentResult

    init {
        reset()
    }

    fun reset() {
        ran.clear()
        behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다", sessionId = "session-1", cliVersion = "1.2.3") }
    }

    override fun run(job: AgentJob): AgentResult {
        ran += job.attempt.taskId.value
        return behavior(job)
    }
}

class FakeChangePublisher : ChangePublisher {
    // PR을 열 때 넘겨받은 검증. "폴더: 명령"이다.
    val checks: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var push: () -> Boolean

    @Volatile
    lateinit var open: () -> String

    init {
        reset()
    }

    fun reset() {
        push = { true }
        open = { PR_URL }
        checks.clear()
    }

    override fun push(task: Task): Boolean = push.invoke()

    override fun openPullRequest(task: Task, agentResponse: String?, checks: List<CheckRun>): String {
        this.checks += checks.map { "${it.directory}: ${it.command}" }
        return open.invoke()
    }

    companion object {
        const val PR_URL = "https://github.com/octo/sample/pull/1"
    }
}

class FakeIssueReader : IssueReader {
    // 이슈를 쓴 사람과 저장소의 관계.
    @Volatile
    var association: String = "OWNER"

    override fun find(repo: String, number: Int): Issue =
        Issue(number, "제목", "본문", IssueAuthor("octo", association), comments = emptyList())
}

class FakeWorkspaceManager : WorkspaceManager {
    // 작업 공간이 남아 있는 작업의 id.
    val remaining: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // agent가 바꾼 파일.
    @Volatile
    var changedFiles: List<String> = emptyList()

    override fun prepare(task: Task): Workspace {
        remaining += task.id.value
        return get(task)
    }

    override fun get(task: Task) = Workspace(Path.of("/workspaces", task.id.value), task.branchName, Path.of("/git", task.id.value))

    override fun changedFiles(task: Task): List<String> = changedFiles

    override fun removeIgnoredFiles(task: Task) {}

    override fun remove(task: Task) {
        remaining -= task.id.value
    }
}

class FakeCheckRunner : CheckRunner {
    // 실행한 검증. "image 폴더: 명령"이다.
    val ran: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var behavior: (CheckRun) -> CheckResult?

    init {
        reset()
    }

    fun reset() {
        ran.clear()
        behavior = { CheckResult(passed = true) }
    }

    override fun run(attempt: TaskAttempt, workspace: Workspace, image: String, check: CheckRun): CheckResult? {
        ran += "$image ${check.directory}: ${check.command}"
        return behavior(check)
    }
}
