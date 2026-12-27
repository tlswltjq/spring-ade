package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentRuntime
import com.ade.domain.CancelSignal
import com.ade.domain.CheckOutput
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.CheckRunner
import com.ade.domain.ContainerOwner
import com.ade.domain.ResourceCredentials
import com.ade.domain.Workspace
import java.io.IOException
import java.io.Reader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Duration
import org.springframework.stereotype.Component

// 검증 명령을 agent와 같은 image와 제한의 새 container에서 실행한다. agent의 인증 정보는 넘기지 않는다.
@Component
@ConditionalOnWorker
class ContainerCheckRunner(
    private val launcher: AgentLauncher,
    private val credentials: ResourceCredentials,
) : CheckRunner {
    override fun run(owner: ContainerOwner, workspace: Workspace, runtime: AgentRuntime, check: CheckRun, cancel: CancelSignal): CheckResult? {
        if (isGone(workspace, check.directory)) return null

        // 표준 오류를 표준 출력에 합친다. process의 표준 오류에는 docker 명령의 오류만 남는다.
        // 여러 줄이나 pipe로 적은 명령은 하나만 실패해도 멈추고 실패로 끝낸다.
        val script = "exec 2>&1\nset -eo pipefail\ncd \"$1\"\n${check.command}"
        val running: RunningAgent = launcher.startCheck(owner, workspace, runtime, listOf("bash", "-c", script, "check", check.directory))
        val process: Process = running.process
        // 정하지 않으면 이 컴퓨터의 locale로 읽어 한글이 깨질 수 있다.
        val outputTail = Tail(process.inputReader(Charsets.UTF_8))
        val errors = Tail(process.errorReader(Charsets.UTF_8))

        val finished: Boolean = running.use {
            process.outputStream.close()
            running.waitFor(check.timeLimit, cancel).also {
                // 닫으면 아직 읽지 않은 출력이 사라진다.
                if (it) listOf(outputTail, errors).forEach { tail -> tail.join(READ_LIMIT) }
                // 막 띄웠으면 container가 아직 없을 수 있다. 신호는 생길 때까지 기다렸다 보내므로, 닫은 뒤에 생겨 남는 일이 없다.
                if (!it) running.signal("KILL")
            }
        }
        listOf(outputTail, errors).forEach { it.join() }
        // agent가 자기 token을 파일에 적었으면 검증이 그것을 출력할 수 있다. 출력은 실패 이유로 DB에 남는다.
        val output: String = credentials.mask(outputTail.text())

        if (!finished && cancel.isReceived) return CheckResult(passed = false, reason = "취소했습니다.", output = output, image = running.image)
        if (!finished) {
            return CheckResult(passed = false, reason = "시간 상한(${check.timeLimit.toSeconds()}초)을 넘겼습니다.", output = output, image = running.image)
        }
        val exitCode: Int = process.exitValue()
        check(exitCode != DOCKER_FAILED) { "container를 띄우지 못했다: ${errors.text()}" }
        return CheckResult(passed = exitCode == 0, reason = "exit $exitCode".takeIf { exitCode != 0 }, output = output, image = running.image)
    }

    // link를 따라가지 않는다. 그 폴더나 위의 폴더가 다른 것으로 바뀌었으면 실행해서 실패하게 둔다.
    private fun isGone(workspace: Workspace, directory: String): Boolean {
        // 작업 공간에서 그 폴더까지 차례대로 내려간다.
        val directories: List<Path> = Path.of(directory).runningFold(workspace.directory) { parent, name -> parent.resolve(name) }
        val missing: Path? = directories.firstOrNull { !Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        if (missing != null) return Files.notExists(missing, LinkOption.NOFOLLOW_LINKS)
        // git은 빈 폴더를 모른다. 파일이 하나도 없으면 commit에도 없는 폴더다.
        return Files.walk(directories.last()).use { paths -> paths.allMatch { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) } }
    }

    // 끝부분만 남기며 끝까지 읽는다. 앞을 버릴 때는 거기에 나온 실패한 테스트를 골라 남긴다. 테스트의 출력을 모두 보이는 저장소는 실패한 뒤에도 수십만 자를 쓴다.
    private class Tail(private val reader: Reader) {
        private val text = StringBuilder()
        private val failures = StringBuilder()
        private val thread: Thread = Thread.ofVirtual().name("check-output").start {
            val buffer = CharArray(8192)
            try {
                while (true) {
                    val count: Int = reader.read(buffer)
                    if (count < 0) break
                    text.append(buffer, 0, count)
                    // 조금씩 자주 버리면 그때마다 남은 것을 모두 옮긴다.
                    if (text.length > MAX_LENGTH * 2) drop()
                }
            } catch (e: IOException) {
                // 시간을 넘겨 강제로 끝냈다. 읽은 데까지만 쓴다.
            }
        }

        fun join(limit: Duration) {
            thread.join(limit)
        }

        fun join() = thread.join()

        fun text(): String {
            if (text.length > MAX_LENGTH) drop()
            return "$failures$text".trim()
        }

        private fun drop() {
            val end: Int = findCut(text.length - MAX_LENGTH)
            CheckOutput(text.substring(0, end)).describeFailures(MAX_FAILURE_LINE_LENGTH)
                .forEach { if (failures.length + it.length <= MAX_FAILURES_LENGTH) failures.append(it) }
            text.delete(0, end)
        }

        // 실패한 테스트의 이름과 그 아래의 이유가 나뉘지 않게 자른다.
        private fun findCut(from: Int): Int {
            val end: Int = nextLine(from)
            val lastLine: String = text.substring(text.lastIndexOf("\n", end - 2) + 1, end)
            return if (CheckOutput(lastLine).hasFailures) nextLine(end) else end
        }

        // 한 줄이 아주 길면 그 가운데를 자른다.
        private fun nextLine(from: Int): Int = text.indexOf("\n", from).let { if (it in from..from + MAX_LINE_LENGTH) it + 1 else from }
    }

    companion object {
        private const val MAX_LENGTH = 200_000
        private const val MAX_LINE_LENGTH = 10_000
        private const val MAX_FAILURE_LINE_LENGTH = 1_000
        private const val MAX_FAILURES_LENGTH = 50_000
        private val READ_LIMIT: Duration = Duration.ofSeconds(10)

        // docker run이 container를 띄우지 못하면 이 값으로 끝난다.
        private const val DOCKER_FAILED = 125
    }
}
