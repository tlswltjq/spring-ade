package com.ade.storage

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

// 금방 끝나는 명령(git, docker)을 한 번 실행하고 표준 출력을 돌려준다. 실패하거나 시간을 넘기면 IllegalStateException이다.
class CommandLine(
    private val program: String,
    private val timeout: Duration,
    // 모든 실행에 넣는 환경 변수. 다른 process에 보이는 인자와 달리 인증 정보를 넣어도 된다.
    private val environment: Map<String, String> = emptyMap(),
) {
    // input은 표준 입력으로 넣는다.
    fun run(directory: Path, vararg arguments: String, input: String = ""): String {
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
                process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
            } finally {
                // 서버가 멈추거나 시간을 넘기면 남기지 않는다. 이미 끝났으면 아무 일도 없다.
                process.destroy()
            }
            // git은 하위 명령 앞에 option이 온다. 하위 명령은 소문자와 "-"로만 되어 있다.
            val name = "$program ${arguments.firstOrNull { SUBCOMMAND.matches(it) }.orEmpty()}"
            check(finished) { "$name: ${timeout.toSeconds()}초 안에 끝나지 않았다" }
            check(process.exitValue() == 0) { "$name: exit ${process.exitValue()}\n${read(errors)}" }
            return read(output)
        } finally {
            Files.deleteIfExists(inputFile)
            Files.deleteIfExists(output)
            Files.deleteIfExists(errors)
        }
    }

    // UTF-8이 아닌 byte는 다른 글자로 바꿔 읽는다. Files.readString은 예외를 던진다. git diff에는 이미지의 내용도 나온다.
    private fun read(file: Path): String = String(Files.readAllBytes(file), Charsets.UTF_8)

    companion object {
        private val SUBCOMMAND = Regex("[a-z][a-z-]*")
    }
}
