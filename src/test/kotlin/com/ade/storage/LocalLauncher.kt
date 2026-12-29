package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.ContainerOwner
import com.ade.domain.Workspace
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

// container 없이, 작업 공간에서 명령을 바로 실행한다. claude와 codex는 가짜(src/test/resources/fake-claude, fake-codex)로 바꾼다. bash가 필요하다.
class LocalLauncher : AgentLauncher {
    // 띄운 차례대로다.
    val started: MutableList<Started> = CopyOnWriteArrayList()

    // Docker가 답하지 않는 때처럼 신호를 보내지 못한다.
    var signalFails = false

    override fun start(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, command: List<String>, environment: Map<String, String>): RunningAgent {
        val local: List<String> = SCRIPTS[command.first()]?.let { listOf("bash", it.path) + command.drop(1) } ?: command
        val process: Process = ProcessBuilder(local)
            .directory(workspace.directory.toFile())
            .apply { environment().putAll(environment) }
            .start()
        started += Started(command, environment, process)
        return LocalAgent(runtime.image, process)
    }

    class Started(val command: List<String>, val environment: Map<String, String>, val process: Process)

    private inner class LocalAgent(override val image: String, override val process: Process) : RunningAgent {
        override fun signal(signal: String) {
            check(!signalFails) { "docker kill이 실패했다" }
            ProcessBuilder("kill", "-$signal", process.pid().toString()).start().waitFor(10, TimeUnit.SECONDS)
        }

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }

    companion object {
        private val SCRIPTS: Map<String, File> = listOf("claude", "codex")
            .associateWith { File(checkNotNull(LocalLauncher::class.java.getResource("/fake-$it/$it")).toURI()) }
    }
}

// 저장소가 필요 없는 명령을 빈 폴더에서 바로 실행한다.
class LocalBareLauncher : BareLauncher {
    private val launcher = LocalLauncher()

    override fun startBare(owner: ContainerOwner, image: String, command: List<String>, environment: Map<String, String>): RunningAgent {
        val directory: Path = Files.createTempDirectory("ade-bare")
        return launcher.start(owner, Workspace(directory, branch = "", gitDirectory = directory), AgentRuntime(image), command, environment)
    }
}
