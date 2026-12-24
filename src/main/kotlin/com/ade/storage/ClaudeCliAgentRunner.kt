package com.ade.storage

import com.ade.ConditionalOnWorker
import com.ade.domain.AgentJob
import com.ade.domain.AgentNotStartedException
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.BillingType
import com.ade.domain.ResourceCredentials
import com.ade.domain.rethrowIfInterrupted
import java.io.IOException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

// Claude Code의 CLI(claude -p)를 한 번 실행한다. prompt는 표준 입력으로 넣고 결과는 표준 출력에서 읽는다.
@Component
@ConditionalOnWorker
class ClaudeCliAgentRunner(
    private val launcher: AgentLauncher,
    private val credentials: ResourceCredentials,
    private val jsonMapper: JsonMapper,
    // 시간을 넘겼거나 취소한 agent에 멈추라는 신호를 보내고 기다리는 시간.
    private val grace: Duration = Duration.ofSeconds(20),
) : AgentRunner {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun run(job: AgentJob): AgentResult {
        val agent: AgentProfile = job.assignment.agent.profile
        val resource: AgentResource = job.assignment.reservation.resource
        val credential: String = credentials.get(resource)
        val sessionId: String = UUID.randomUUID().toString()
        val output = ClaudeOutput(jsonMapper)
        val errors = ArrayDeque<String>()

        val running: RunningAgent = try {
            launcher.start(job.attempt, job.workspace, job.image, command(agent, sessionId), environment(resource, credential))
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            throw AgentNotStartedException(e)
        }
        val process: Process = running.process
        // 출력을 읽지 않으면 pipe가 차서 agent가 멈춘다. 입력과 출력을 따로 다룬다.
        val readers: List<Thread> = listOf(
            read("claude-output") { process.inputStream.bufferedReader().forEachLine { output.accept(mask(it, credential)) } },
            read("claude-errors") {
                process.errorStream.bufferedReader().forEachLine {
                    errors.addLast(mask(it, credential))
                    if (errors.size > MAX_ERROR_LINES) errors.removeFirst()
                }
            },
        )
        // 시간 안에 스스로 끝났는지.
        val finished: Boolean = running.use {
            read("claude-prompt") { process.outputStream.bufferedWriter().use { it.write(prompt(job)) } }
            val exited: Boolean = running.waitFor(agent.timeLimit, job.cancel)
            // 닫으면 아직 읽지 않은 출력이 사라진다. 스스로 끝났으면 마지막 줄(result)까지 읽고 닫는다.
            if (exited || stop(running)) {
                readers.forEach { it.join(grace) }
            }
            exited
        }
        readers.forEach { it.join() }

        val result: AgentResult = toResult(job, output, finished, sessionId, running.image)
        if (result.deniedTools.isNotEmpty()) {
            log.warn("허용하지 않은 도구를 거절했다: attempt={} {}", job.attempt.id.value, result.deniedTools)
        }
        if (result.outcome != AgentOutcome.SUCCEEDED) {
            log.warn(
                "agent가 성공하지 못했다: attempt={} outcome={} exit={} {}\n{}",
                job.attempt.id.value, result.outcome, process.exitValue(), result.failureReason, errors.joinToString("\n"),
            )
        }
        return result
    }

    private fun command(agent: AgentProfile, sessionId: String): List<String> = buildList {
        addAll(listOf("claude", "-p", "--output-format", "stream-json", "--verbose"))
        // 대상 저장소에 든 hook, 환경 변수, MCP 서버를 쓰지 않는다. 빼면 묻지 않고 적용된다.
        addAll(listOf("--setting-sources", "user", "--strict-mcp-config", "--disable-slash-commands"))
        // 쓸 수 있는 도구와, 그 가운데 묻지 않고 쓰는 것. "Bash(./gradlew *)"의 도구 이름은 Bash다.
        addAll(listOf("--tools", agent.allowedTools.map { it.substringBefore("(") }.distinct().joinToString(",")))
        add("--allowedTools")
        addAll(agent.allowedTools)
        // 답할 사람이 없다. 허용하지 않은 것은 바로 거절한다.
        addAll(listOf("--permission-prompts", "none"))
        addAll(listOf("--model", agent.model, "--max-budget-usd", agent.budgetUsd.toPlainString(), "--session-id", sessionId))
    }

    private fun environment(resource: AgentResource, credential: String): Map<String, String> = mapOf(
        when (resource.type.billing) {
            BillingType.SUBSCRIPTION -> "CLAUDE_CODE_OAUTH_TOKEN"
            BillingType.API_KEY -> "ANTHROPIC_API_KEY"
        } to credential,
        // 명령을 background로 돌리지 못하게 한다. 돌리면 명령이 끝나기 전에 성공한 result가 먼저 나온다.
        "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" to "1",
    )

    // 역할은 명령의 인자로 넘기지 않는다. 서버의 locale이 UTF-8이 아니면 Java가 인자의 한글을 ?로 바꾼다.
    private fun prompt(job: AgentJob): String =
        job.assignment.agent.profile.role?.let { "# 역할\n\n$it\n\n${job.prompt}" } ?: job.prompt

    // SIGINT를 받으면 claude가 그때까지의 사용량을 담은 result를 남기고 끝난다. SIGTERM이면 남기지 않는다.
    // 둘 다 듣지 않으면 false다. 닫을 때 강제로 끝난다.
    private fun stop(running: RunningAgent): Boolean = listOf("INT", "TERM").any { signal ->
        running.signal(signal)
        running.process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)
    }

    private fun toResult(job: AgentJob, output: ClaudeOutput, finished: Boolean, sessionId: String, image: String): AgentResult {
        val agent: AgentProfile = job.assignment.agent.profile
        val result: ClaudeResult? = output.result
        val (outcome: AgentOutcome, reason: String?) = when {
            // 멈추라는 신호를 보내는 사이에 일을 마쳤으면 성공이다.
            result != null && !result.isError -> AgentOutcome.SUCCEEDED to null
            !finished && job.cancel.isReceived -> AgentOutcome.CANCELED to "사람이 취소해 멈췄습니다."
            !finished -> AgentOutcome.TIMED_OUT to "시간 상한(${agent.timeLimit.toSeconds()}초)을 넘겨 멈췄습니다."
            result == null -> AgentOutcome.FAILED to "agent가 결과를 남기지 않고 끝났습니다."
            result.limitExceeded -> AgentOutcome.LIMIT_EXCEEDED to "사용 한도에 걸렸습니다: ${result.text}"
            result.subtype == "error_max_budget_usd" -> AgentOutcome.BUDGET_EXCEEDED to "금액 상한 ${agent.budgetUsd.toPlainString()}달러를 넘겨 멈췄습니다."
            else -> AgentOutcome.FAILED to "agent가 오류로 끝났습니다: ${result.text ?: result.subtype}"
        }
        return AgentResult(
            outcome = outcome,
            finalResponse = result?.text.takeIf { outcome == AgentOutcome.SUCCEEDED },
            failureReason = reason,
            sessionId = sessionId,
            cliVersion = output.cliVersion,
            image = image,
            deniedTools = result?.deniedTools ?: emptyList(),
            usage = output.usage,
            quotas = output.quotas,
            agentStarted = output.started,
        )
    }

    // agent는 자기가 쓰는 token을 읽을 수 있다. 응답은 공개된 PR의 본문이 되므로, 섞여 나와도 남기지 않는다.
    private fun mask(line: String, credential: String): String = line.replace(credential, "***")

    private fun read(name: String, action: () -> Unit): Thread = Thread.ofVirtual().name(name).start {
        try {
            action()
        } catch (e: IOException) {
            // agent가 먼저 끝나면 입력을 다 받지 않는다. 강제로 끝내면 출력도 도중에 닫힌다. 결과는 남은 출력으로 정한다.
            log.debug("agent와의 연결이 닫혔다: {}", name, e)
        }
    }

    companion object {
        private const val MAX_ERROR_LINES = 20
    }
}
