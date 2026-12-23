package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.CheckResult
import com.ade.domain.CheckRun
import com.ade.domain.CheckRunner
import com.ade.domain.TaskAttempt
import com.ade.domain.Workspace
import java.io.IOException
import java.io.Reader
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.springframework.stereotype.Component

// 검증 명령을 agent와 같은 image와 제한의 새 container에서 실행한다. agent의 인증 정보는 넘기지 않는다.
@Component
@ConditionalOnWorker
class ContainerCheckRunner(
    private val launcher: AgentLauncher,
) : CheckRunner {
    override fun run(attempt: TaskAttempt, workspace: Workspace, image: String, check: CheckRun): CheckResult {
        // 표준 오류를 표준 출력에 합친다. process의 표준 오류에는 docker 명령의 오류만 남는다.
        // 폴더째 지웠으면 확인할 것이 없다.
        val script = "exec 2>&1\n[ -d \"$1\" ] || exit 0\ncd \"$1\" || exit 1\n${check.command}"
        val running: RunningAgent = launcher.start(attempt, workspace, image, listOf("bash", "-c", script, "check", check.directory))
        val process: Process = running.process
        val output = Tail(process.inputReader())
        val errors = Tail(process.errorReader())

        val finished: Boolean = running.use {
            process.outputStream.close()
            process.waitFor(check.timeLimit.toMillis(), TimeUnit.MILLISECONDS).also {
                // 닫으면 아직 읽지 않은 출력이 사라진다.
                if (it) listOf(output, errors).forEach { tail -> tail.join(READ_LIMIT) }
            }
        }
        listOf(output, errors).forEach { it.join() }

        if (!finished) {
            return CheckResult(passed = false, reason = "시간 상한(${check.timeLimit.toSeconds()}초)을 넘겼습니다.", output = output.text())
        }
        val exitCode: Int = process.exitValue()
        check(exitCode != DOCKER_FAILED) { "container를 띄우지 못했다: ${errors.text()}" }
        return CheckResult(passed = exitCode == 0, reason = "exit $exitCode".takeIf { exitCode != 0 }, output = output.text())
    }

    // 끝부분만 남기며 끝까지 읽는다.
    private class Tail(private val reader: Reader) {
        private val text = StringBuilder()
        private val thread: Thread = Thread.ofVirtual().name("check-output").start {
            val buffer = CharArray(8192)
            try {
                while (true) {
                    val count: Int = reader.read(buffer)
                    if (count < 0) break
                    text.append(buffer, 0, count)
                    if (text.length > MAX_LENGTH) text.delete(0, text.length - MAX_LENGTH)
                }
            } catch (e: IOException) {
                // 시간을 넘겨 강제로 끝냈다. 읽은 데까지만 쓴다.
            }
        }

        fun join(limit: Duration) {
            thread.join(limit)
        }

        fun join() = thread.join()

        fun text(): String = text.toString().trim()
    }

    companion object {
        private const val MAX_LENGTH = 4000
        private val READ_LIMIT: Duration = Duration.ofSeconds(10)

        // docker run이 container를 띄우지 못하면 이 값으로 끝난다.
        private const val DOCKER_FAILED = 125
    }
}
