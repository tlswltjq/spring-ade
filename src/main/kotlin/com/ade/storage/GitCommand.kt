package com.ade.storage

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

// git 명령을 한 번 실행하고 출력을 돌려준다. 실패하면 예외다.
class GitCommand(
    private val timeout: Duration = Duration.ofMinutes(10),
) {
    fun run(directory: Path, vararg arguments: String): String {
        // 출력은 파일로 받는다. pipe로 받으면 다 읽을 때까지 기다리느라 시간 상한을 지킬 수 없다.
        val output: Path = Files.createTempFile("ade-git", ".log")
        try {
            val process: Process = ProcessBuilder("git", *arguments)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .apply {
                    // 로그인이 필요하면 묻지 않고 실패한다. 서버에는 답할 사람이 없다.
                    environment()["GIT_TERMINAL_PROMPT"] = "0"
                    environment()["GCM_INTERACTIVE"] = "never"
                }
                .start()
            val finished: Boolean = try {
                process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
            } finally {
                // 서버가 멈추거나 시간을 넘기면 남기지 않는다. 이미 끝났으면 아무 일도 없다.
                process.destroy()
            }
            check(finished) { "git ${arguments.first()}: ${timeout.toSeconds()}초 안에 끝나지 않았다" }
            val text: String = Files.readString(output)
            check(process.exitValue() == 0) { "git ${arguments.first()}: exit ${process.exitValue()}\n$text" }
            return text
        } finally {
            Files.deleteIfExists(output)
        }
    }
}
