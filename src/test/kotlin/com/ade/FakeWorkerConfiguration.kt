package com.ade

import com.ade.domain.AgentOutcome
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.ChangePublisher
import com.ade.domain.Task
import com.ade.domain.TaskAttempt
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

// worker를 켠 서버를 agent와 GitHub 없이 띄운다. 테스트마다 할 일을 바꿔 끼운다.
@TestConfiguration(proxyBeanMethods = false)
class FakeWorkerConfiguration {
    @Bean
    fun agentRunner(): FakeAgentRunner = FakeAgentRunner()

    @Bean
    fun changePublisher(): FakeChangePublisher = FakeChangePublisher()
}

class FakeAgentRunner : AgentRunner {
    // 실행한 작업의 id. 실행한 차례대로다.
    val ran: MutableList<String> = CopyOnWriteArrayList()

    @Volatile
    lateinit var behavior: (Task) -> AgentResult

    init {
        reset()
    }

    fun reset() {
        ran.clear()
        behavior = { AgentResult(AgentOutcome.SUCCEEDED, finalResponse = "고쳤다", sessionId = "session-1", cliVersion = "1.2.3") }
    }

    override fun run(task: Task, attempt: TaskAttempt): AgentResult {
        ran += task.id.value
        return behavior(task)
    }
}

class FakeChangePublisher : ChangePublisher {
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
    }

    override fun push(task: Task): Boolean = push.invoke()

    override fun openPullRequest(task: Task, agentResponse: String?): String = open.invoke()

    companion object {
        const val PR_URL = "https://github.com/octo/sample/pull/1"
    }
}
