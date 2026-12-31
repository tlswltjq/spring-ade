package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.ContainerOwner
import com.ade.domain.Workspace
import java.io.File
import java.io.IOException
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

    // 시작할 때 넣은 파일을 지우지 못한다.
    var removalFails = false

    override fun start(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, command: List<String>, environment: Map<String, String>, startupFiles: StartupFiles?): RunningAgent {
        val local: List<String> = SCRIPTS[command.first()]?.let { listOf("bash", it.path) + command.drop(1) } ?: command
        // container의 폴더 대신 임시 폴더에 두고, 그 자리를 환경 변수로 알린다. 가짜 codex가 읽는다.
        val startup: Path? = startupFiles?.let { files ->
            Files.createTempDirectory("ade-startup").also { directory -> files.files.forEach { (name, content) -> Files.writeString(directory.resolve(name), content) } }
        }
        val process: Process = ProcessBuilder(local)
            .directory(workspace.directory.toFile())
            .apply {
                environment().putAll(environment)
                // 서버의 환경 변수가 가짜에 섞이지 않게 한다.
                environment().remove("CODEX_HOME")
                startup?.let { environment()["CODEX_HOME"] = it.toString() }
            }
            .start()
        started += Started(command, environment, process, startupFiles, startup)
        return LocalAgent(runtime.image, process, startup)
    }

    class Started(
        val command: List<String>,
        val environment: Map<String, String>,
        val process: Process,
        val startupFiles: StartupFiles? = null,
        // 시작할 때 넣은 파일을 둔 폴더.
        val startupDirectory: Path? = null,
    )

    private inner class LocalAgent(override val image: String, override val process: Process, private val startup: Path?) : RunningAgent {
        override fun removeStartupFiles() {
            if (removalFails) throw IOException("파일을 지우지 못했다")
            startup?.let { directory -> Files.list(directory).use { files -> files.forEach(Files::delete) } }
        }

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
