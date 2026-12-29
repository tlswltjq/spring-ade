package com.ade.storage

import com.ade.domain.AgentAction
import com.ade.domain.AgentInterruptedException
import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.BillingType
import com.ade.domain.CancelSignal
import com.ade.domain.ResourceCredentials
import com.ade.domain.rethrowIfInterrupted
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper

// Claude Code의 CLI(claude -p)를 한 번 실행한다. prompt는 표준 입력으로 넣고 결과는 표준 출력에서 읽는다.
class ClaudeCliAgentRunner(
    private val launcher: AgentLauncher,
    private val credentials: ResourceCredentials,
    private val jsonMapper: JsonMapper,
    // 시간을 넘겼거나 취소한 agent에 멈추라는 신호를 보내고 기다리는 시간.
    private val grace: Duration = Duration.ofSeconds(20),
    // 서버가 멈추는 중에 쓴 양을 받으려고 기다리는 시간. Spring은 container를 지우는 것까지 30초만 기다린다.
    private val shutdownGrace: Duration = Duration.ofSeconds(8),
) : AgentRunner {
    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun run(job: AgentJob): AgentResult = run(
        ClaudeCall(
            name = "attempt=${job.attempt.id.value}",
            agent = job.assignment.agent.profile,
            resource = job.assignment.reservation.resource,
            tools = job.assignment.agent.profile.allowedTools,
            prompt = promptWithRole(job),
            cancel = job.cancel,
            onAction = job.onAction,
        ),
    ) { command, environment -> launcher.start(job, command, environment) }

    // start는 명령과 환경 변수를 받아 container를 띄운다.
    fun run(call: ClaudeCall, start: (List<String>, Map<String, String>) -> RunningAgent): AgentResult {
        val credential: String = credentials.get(call.resource)
        val sessionId: String = UUID.randomUUID().toString()
        val output = ClaudeOutput(jsonMapper, call.onAction)

        val running: RunningAgent = start(command(call, sessionId), environment(call, credential))
        val process: Process = running.process
        val streams = AgentStreams(process, credentials, output::accept)
        // 시간 안에 스스로 끝났는지. 서버가 멈추면서 끊었으면 null이다.
        val finished: Boolean? = running.use {
            streams.start("claude-prompt") { process.outputStream.bufferedWriter().use { it.write(call.prompt) } }
            try {
                val exited: Boolean = running.waitFor(call.agent.timeLimit, call.cancel)
                // 닫으면 아직 읽지 않은 출력이 사라진다. 스스로 끝났으면 마지막 줄(result)까지 읽고 닫는다.
                if (exited || stop(running)) {
                    streams.join(grace)
                }
                exited
            } catch (e: InterruptedException) {
                awaitUsage(running, streams)
                null
            }
        }
        streams.join()

        if (finished == null) {
            // 멈추라는 신호를 보내는 사이에 일을 마쳤으면 성공이다. 다시 켜면 이어서 검증한다.
            val end: Pair<AgentOutcome, String?> = if (output.result?.isError == false) AgentOutcome.SUCCEEDED to null else AgentOutcome.INTERRUPTED to AgentResult.SERVER_STOPPED
            throw AgentInterruptedException(toResult(output, end, sessionId, running.image))
        }
        return toResult(output, judge(call, output.result, finished), sessionId, running.image).also { streams.logProblems(call.name, it, process.exitValue()) }
    }

    private fun command(call: ClaudeCall, sessionId: String): List<String> = buildList {
        addAll(listOf("claude", "-p", "--output-format", "stream-json", "--verbose"))
        // 대상 저장소에 든 hook, 환경 변수, MCP 서버를 쓰지 않는다. 빼면 묻지 않고 적용된다.
        addAll(listOf("--setting-sources", "user", "--strict-mcp-config", "--disable-slash-commands"))
        // 쓸 수 있는 도구와, 그 가운데 묻지 않고 쓰는 것. "Bash(./gradlew *)"의 도구 이름은 Bash다.
        // 빈 값이면 도구를 하나도 쓸 수 없다.
        addAll(listOf("--tools", call.tools.map { it.substringBefore("(") }.distinct().joinToString(",")))
        if (call.tools.isNotEmpty()) {
            add("--allowedTools")
            addAll(call.tools)
        }
        // 답할 사람이 없다. 허용하지 않은 것은 바로 거절한다.
        addAll(listOf("--permission-prompts", "none"))
        addAll(listOf("--model", call.agent.model, "--max-budget-usd", call.agent.budgetUsd.toPlainString(), "--session-id", sessionId))
    }

    private fun environment(call: ClaudeCall, credential: String): Map<String, String> = environment(call.agent, call.resource, credential) +
        // 도구가 없어도 글에 있는 "@경로"의 파일은 CLI가 읽어 붙인다. 도구 없이 실행할 때는 파일을 하나도 읽지 않게 한다.
        if (call.tools.isEmpty()) mapOf("CLAUDE_CODE_DISABLE_ATTACHMENTS" to "1") else emptyMap()

    private fun environment(agent: AgentProfile, resource: AgentResource, credential: String): Map<String, String> = mapOf(
        when (resource.type.billing) {
            BillingType.SUBSCRIPTION -> "CLAUDE_CODE_OAUTH_TOKEN"
            BillingType.API_KEY -> "ANTHROPIC_API_KEY"
        } to credential,
        // 명령을 background로 돌리지 못하게 한다. 돌리면 명령이 끝나기 전에 성공한 result가 먼저 나온다.
        "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" to "1",
        // 정하지 않으면 명령을 2분에 끊는다. 처음 받는 것이 많거나 DB를 띄우는 테스트는 그보다 오래 걸려, agent가 결과를 보지 못하고 같은 명령을 되풀이한다.
        "BASH_DEFAULT_TIMEOUT_MS" to minOf(COMMAND_LIMIT, agent.timeLimit).toMillis().toString(),
        // agent가 명령마다 더 길게 정할 수 있는 상한.
        "BASH_MAX_TIMEOUT_MS" to agent.timeLimit.toMillis().toString(),
        // 입력을 기다리는 명령이 위의 상한까지 멈춰 있지 않게 한다. image에 파일이 없으면 bash가 지나친다.
        "BASH_ENV" to "/opt/no-input.sh",
        // 없으면 bash가 원격 접속으로 띄운 것으로 여겨(입력이 socket이고 SHLVL이 1) BASH_ENV를 읽지 않는다. 그 아래의 script만 읽어 pipe로 받은 입력을 잃는다.
        "SHLVL" to "1",
    )

    // SIGINT를 받으면 claude가 그때까지의 사용량을 담은 result를 남기고 끝난다. SIGTERM이면 남기지 않는다.
    // 둘 다 듣지 않으면 false다. 닫을 때 강제로 끝난다.
    private fun stop(running: RunningAgent): Boolean = listOf("INT", "TERM").any { signal ->
        running.signal(signal)
        running.process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)
    }

    // 서버가 멈추는 중이다. 쓴 양을 담은 result가 오기를 잠깐 기다린다. 신호를 보내지 못했으면 받은 것만 쓴다. 다른 예외를 던지면 agent의 실패로 적힌다.
    private fun awaitUsage(running: RunningAgent, streams: AgentStreams) {
        try {
            running.signal("INT")
            if (running.process.waitFor(shutdownGrace.toMillis(), TimeUnit.MILLISECONDS)) streams.join(READ_LIMIT)
        } catch (e: Exception) {
            rethrowIfInterrupted(e)
            log.warn("멈추는 agent가 쓴 양을 받지 못했다: {}", e.toString())
        }
    }

    // 어떻게 끝났는지와 그 이유.
    private fun judge(call: ClaudeCall, result: ClaudeResult?, finished: Boolean): Pair<AgentOutcome, String?> {
        val agent: AgentProfile = call.agent
        return when {
            // 멈추라는 신호를 보내는 사이에 일을 마쳤으면 성공이다.
            result != null && !result.isError -> AgentOutcome.SUCCEEDED to null
            !finished && call.cancel.isReceived -> AgentOutcome.CANCELED to "사람이 취소해 멈췄습니다."
            !finished -> AgentOutcome.TIMED_OUT to "제한 시간(${agent.timeLimit.toSeconds()}초)을 넘겨 멈췄습니다."
            result == null -> AgentOutcome.FAILED to "에이전트가 결과를 남기지 않고 끝났습니다."
            result.limitExceeded -> AgentOutcome.LIMIT_EXCEEDED to "사용 한도에 걸렸습니다: ${result.text}"
            result.subtype == "error_max_budget_usd" -> AgentOutcome.BUDGET_EXCEEDED to "비용 상한 ${agent.budgetUsd.toPlainString()}달러를 넘겨 멈췄습니다."
            else -> AgentOutcome.FAILED to "에이전트가 오류로 끝났습니다: ${result.text ?: result.subtype}"
        }
    }

    private fun toResult(output: ClaudeOutput, end: Pair<AgentOutcome, String?>, sessionId: String, image: String): AgentResult {
        val (outcome: AgentOutcome, reason: String?) = end
        val result: ClaudeResult? = output.result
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

    companion object {
        private val READ_LIMIT: Duration = Duration.ofSeconds(2)
        private val COMMAND_LIMIT: Duration = Duration.ofMinutes(10)
    }
}

// Claude Code를 한 번 실행하는 데 필요한 것.
class ClaudeCall(
    // 로그에 남길 이름.
    val name: String,
    // 모델과 시간, 금액의 상한을 여기서 읽는다.
    val agent: AgentProfile,
    val resource: AgentResource,
    // 비어 있으면 도구를 하나도 주지 않는다.
    val tools: List<String>,
    val prompt: String,
    val cancel: CancelSignal,
    val onAction: (AgentAction) -> Unit = {},
)
