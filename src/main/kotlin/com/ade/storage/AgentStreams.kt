package com.ade.storage

import com.ade.domain.AgentJob
import java.io.IOException
import java.time.Duration
import org.slf4j.Logger
import org.slf4j.LoggerFactory

// 돌고 있는 agent의 출력을 한 줄씩 읽는다. 읽지 않으면 pipe가 차서 agent가 멈추므로, 표준 출력과 표준 오류를 따로 읽는다.
class AgentStreams(
    process: Process,
    // agent는 자기가 쓰는 인증 정보를 읽을 수 있다. 응답은 공개된 PR의 본문이 되므로, 섞여 나와도 남기지 않는다.
    private val credential: String,
    onOutput: (String) -> Unit,
) {
    private val log: Logger = LoggerFactory.getLogger(javaClass)
    private val errorLines = ArrayDeque<String>()
    private val readers: List<Thread> = listOf(
        start("agent-output") { process.inputStream.bufferedReader().forEachLine { onOutput(mask(it)) } },
        start("agent-errors") {
            process.errorStream.bufferedReader().forEachLine {
                errorLines.addLast(mask(it))
                if (errorLines.size > MAX_ERROR_LINES) errorLines.removeFirst()
            }
        },
    )

    // 표준 오류의 마지막 몇 줄. 다 읽은 뒤에 부른다.
    val errors: String get() = errorLines.joinToString("\n")

    // 다 읽을 때까지 기다린다.
    fun join() = readers.forEach { it.join() }

    fun join(limit: Duration) = readers.forEach { it.join(limit) }

    fun start(name: String, action: () -> Unit): Thread = Thread.ofVirtual().name(name).start {
        try {
            action()
        } catch (e: IOException) {
            // agent가 먼저 끝나면 입력을 다 받지 않는다. 강제로 끝내면 출력도 도중에 닫힌다. 결과는 남은 출력으로 정한다.
            log.debug("agent와의 연결이 닫혔다: {}", name, e)
        }
    }

    private fun mask(line: String): String = line.replace(credential, "***")

    companion object {
        private const val MAX_ERROR_LINES = 20
    }
}

// 역할은 명령의 인자로 넘기지 않는다. 서버의 locale이 UTF-8이 아니면 Java가 인자의 한글을 ?로 바꾼다.
fun promptWithRole(job: AgentJob): String =
    job.assignment.agent.profile.role?.let { "# 역할\n\n$it\n\n${job.prompt}" } ?: job.prompt
