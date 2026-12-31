package com.ade.storage

import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.ContainerOwner
import com.ade.domain.Workspace
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

// agent의 명령과 검증 명령을 띄운다. 서버는 container 안에서 띄운다(DockerAgentContainers).
interface AgentLauncher {
    // owner는 이 명령을 맡은 시도나 확인이다. 예외를 던졌으면 명령을 띄우지 않은 것이다.
    // environment는 이 명령에만 넣는 환경 변수다. 인증 정보도 여기에 넣는다. 다른 process에 보이지 않게 넘긴다.
    // startupFiles는 명령이 시작할 때만 읽는 파일이다. 읽은 뒤에 RunningAgent.removeStartupFiles로 지운다.
    fun start(
        owner: ContainerOwner,
        workspace: Workspace,
        runtime: AgentRuntime,
        command: List<String>,
        environment: Map<String, String> = emptyMap(),
        startupFiles: StartupFiles? = null,
    ): RunningAgent

    // 검증 명령을 띄운다. agent가 다음 실행을 위해 남긴 것(받아 둔 라이브러리 등)은 쓰지 않는다. 바꿔 두었을 수 있다.
    fun startCheck(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, command: List<String>): RunningAgent = start(owner, workspace, runtime, command)
}

// 명령이 시작할 때만 읽는 파일. container의 폴더 하나에 두었다가, 명령이 읽은 뒤에 지운다.
// agent가 실행하는 명령이 읽으면 안 되는 인증 정보를 넘길 때 쓴다. 환경 변수는 container가 끝날 때까지 /proc에 남는다.
class StartupFiles(
    // container 안의 폴더. 명령은 이 폴더에 쓸 수 있다.
    val directory: String,
    // 파일의 이름과 내용.
    val files: Map<String, String>,
) {
    init {
        require(files.keys.all { it.isNotBlank() && "/" !in it && it != "." && it != ".." }) { "폴더 바로 아래의 파일만 둘 수 있다" }
    }
}

// 저장소도 받아 둔 라이브러리도 연결하지 않고 명령을 띄운다. 파일이 필요 없는 일(이슈 분류)에 쓴다.
interface BareLauncher {
    // 작업의 container와 수를 따로 세지 않아, 작업이 모두 돌고 있어도 띄울 수 있다. 예외를 던졌으면 명령을 띄우지 않은 것이다.
    fun startBare(owner: ContainerOwner, image: String, command: List<String>, environment: Map<String, String>): RunningAgent
}

// 돌고 있는 명령 하나. 다 쓰면 닫는다. 닫으면 멈추지 않은 명령도 끝낸다.
interface RunningAgent : AutoCloseable {
    // 실제로 띄운 image. 이름과 id다.
    val image: String
    val process: Process

    // 명령이 끝나거나, 취소가 오거나, 시간이 다 될 때까지 기다린다. 명령이 끝났으면 true다.
    fun waitFor(limit: Duration, cancel: CancelSignal): Boolean {
        try {
            CompletableFuture.anyOf(process.onExit(), cancel.received).get(limit.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // 시간이 다 됐다.
        }
        if (process.isAlive) return false
        // 서버를 Ctrl+C로 멈추면 막 띄우던 docker 명령도 신호를 받고 끝난다. 곧 interrupt가 오므로 기다려 본다. 오지 않으면 명령이 스스로 이렇게 끝난 것이다.
        if (process.exitValue() in SIGNALED) Thread.sleep(STOP_WAIT)
        return true
    }

    // 신호를 명령에 보낸다. 예: INT, TERM. 이미 끝났으면 아무것도 하지 않는다.
    fun signal(signal: String)

    // 시작할 때 넣은 파일(StartupFiles)을 지운다. 지우지 못하면 예외를 던진다. 넣은 것이 없으면 아무것도 하지 않는다.
    fun removeStartupFiles() {}

    companion object {
        private val STOP_WAIT: Duration = Duration.ofSeconds(1)
    }
}
