package com.ade.storage

import com.ade.domain.TaskAttempt
import com.ade.domain.Workspace
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

// container 없이, 작업 공간에서 가짜 claude(src/test/resources/fake-claude)를 바로 실행한다. bash가 필요하다.
class FakeClaudeLauncher : AgentLauncher {
    // 띄운 차례대로다.
    val started: MutableList<Started> = CopyOnWriteArrayList()

    override fun start(attempt: TaskAttempt, workspace: Workspace, command: List<String>, environment: Map<String, String>): RunningAgent {
        check(command.first() == "claude")
        val process: Process = ProcessBuilder(listOf("bash", SCRIPT.path) + command.drop(1))
            .directory(workspace.directory.toFile())
            .apply { environment().putAll(environment) }
            .start()
        started += Started(command, environment, process)
        return LocalAgent(process)
    }

    class Started(val command: List<String>, val environment: Map<String, String>, val process: Process)

    private class LocalAgent(override val process: Process) : RunningAgent {
        override val image: String = "fake-claude"

        override fun signal(signal: String) {
            ProcessBuilder("kill", "-$signal", process.pid().toString()).start().waitFor(10, TimeUnit.SECONDS)
        }

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }

    companion object {
        private val SCRIPT = File(checkNotNull(FakeClaudeLauncher::class.java.getResource("/fake-claude/claude")).toURI())
    }
}
