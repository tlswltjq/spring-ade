package com.ade.storage

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

// 금방 끝나는 명령(git, docker)을 한 번 실행하고 표준 출력을 돌려준다. 실패하면 IllegalStateException, 시간을 넘기면 CommandTimeoutException이다.
// 밖에서 온 신호로 끝났으면 InterruptedException이다. 서버를 Ctrl+C로 멈추면 서버가 띄운 명령도 신호를 받는다. 실패로 저장하지 않고, 다시 켰을 때 이어 간다.
class CommandLine(
    private val program: String,
    private val timeout: Duration,
    // 모든 실행에 넣는 환경 변수. 다른 process에 보이는 인자와 달리 인증 정보를 넣어도 된다.
    private val environment: Map<String, String> = emptyMap(),
) {
    // input은 표준 입력으로 넣는다.
    fun run(directory: Path, vararg arguments: String, input: String = ""): String {
        val output: CommandOutput = runBounded(directory, *arguments, input = input, maxBytes = Int.MAX_VALUE)
        check(!output.cut) { "$program: 출력이 너무 크다" }
        return output.text
    }

    // 출력이 maxBytes를 넘으면 명령을 멈추고 거기까지만 돌려준다.
    // 실패가 아닌데 0으로 끝나지 않는 명령이 있다. 예: 찾은 것이 없는 git grep은 1이다. 그 값을 successCodes에 넣는다.
    fun runBounded(
        directory: Path,
        vararg arguments: String,
        input: String = "",
        maxBytes: Int,
        successCodes: Set<Int> = setOf(0),
    ): CommandOutput {
        // 출력은 파일로 받는다. pipe로 받으면 다 읽을 때까지 기다리느라 시간 상한을 지킬 수 없다.
        val output: Path = Files.createTempFile("ade-$program", ".out")
        val errors: Path = Files.createTempFile("ade-$program", ".err")
        val inputFile: Path = Files.createTempFile("ade-$program", ".in")
        try {
            Files.writeString(inputFile, input)
            val process: Process = ProcessBuilder(program, *arguments)
                .directory(directory.toFile())
                .redirectInput(inputFile.toFile())
                .redirectOutput(output.toFile())
                .redirectError(errors.toFile())
                .apply {
                    // git은 로그인이 필요하면 묻지 않고 실패한다. 서버에는 답할 사람이 없다.
                    environment()["GIT_TERMINAL_PROMPT"] = "0"
                    environment()["GCM_INTERACTIVE"] = "never"
                    environment().putAll(environment)
                }
                .start()
            val finished: Boolean = try {
                waitFor(process, output, maxBytes)
            } finally {
                // 서버가 멈추거나 시간을 넘기면 남기지 않는다. 이미 끝났으면 아무 일도 없다.
                process.destroy()
            }
            // git은 하위 명령 앞에 option이 온다. 하위 명령은 소문자와 "-"로만 되어 있다.
            val name = "$program ${arguments.firstOrNull { SUBCOMMAND.matches(it) }.orEmpty()}"
            if (!finished) throw CommandTimeoutException("$name: ${timeout.toSeconds()}초 안에 끝나지 않았다")
            if (Files.size(output) > maxBytes) return CommandOutput(read(output, maxBytes), read(errors, MAX_ERROR_BYTES), cut = true, exitCode = null)
            if (process.exitValue() in SIGNALED) throw InterruptedException("$name: 신호를 받고 끝났다")
            check(process.exitValue() in successCodes) { "$name: exit ${process.exitValue()}\n${read(errors, MAX_ERROR_BYTES)}" }
            return CommandOutput(read(output, maxBytes), read(errors, MAX_ERROR_BYTES), cut = false, process.exitValue())
        } finally {
            Files.deleteIfExists(inputFile)
            Files.deleteIfExists(output)
            Files.deleteIfExists(errors)
        }
    }

    // 끝났거나 출력이 상한을 넘으면 true, 시간을 넘기면 false다.
    private fun waitFor(process: Process, output: Path, maxBytes: Int): Boolean {
        val deadline: Long = System.nanoTime() + timeout.toNanos()
        while (true) {
            val remaining: Long = deadline - System.nanoTime()
            if (process.waitFor(minOf(remaining, SIZE_CHECK_NANOS), TimeUnit.NANOSECONDS) || Files.size(output) > maxBytes) return true
            if (remaining <= 0) return false
        }
    }

    // UTF-8이 아닌 byte는 다른 글자로 바꿔 읽는다. Files.readString은 예외를 던진다. git diff에는 이미지의 내용도 나온다.
    private fun read(file: Path, maxBytes: Int): String =
        String(Files.newInputStream(file).use { it.readNBytes(maxBytes) }, Charsets.UTF_8)

    companion object {
        private const val SIZE_CHECK_NANOS = 100_000_000L
        private const val MAX_ERROR_BYTES = 1024 * 1024
        private val SUBCOMMAND = Regex("[a-z][a-z-]*")
    }
}

// 서버를 멈추는 신호로 끝난 명령의 exit code. SIGHUP(terminal을 닫았다), SIGINT, SIGTERM이다.
val SIGNALED: Set<Int> = setOf(129, 130, 143)

class CommandTimeoutException(message: String) : IllegalStateException(message)

// 끝까지 실행했으면 exitCode가 있다. 명령의 표준 출력(text)과 오류 출력(errors). cut이면 표준 출력이 상한에서 잘렸다. 마지막 글자나 줄이 온전하지 않을 수 있다.
class CommandOutput(val text: String, val errors: String, val cut: Boolean, val exitCode: Int?)
