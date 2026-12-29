package com.ade.storage

import com.ade.domain.AgentJob
import com.ade.domain.AgentOutcome
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentResult
import com.ade.domain.AgentRunner
import com.ade.domain.CancelSignal
import com.ade.domain.ModelPrice
import com.ade.domain.ModelPrices
import com.ade.domain.ResourceCredentials
import com.ade.domain.ResourceType
import java.time.Duration
import java.util.concurrent.TimeUnit
import tools.jackson.databind.json.JsonMapper

// Codex의 CLI(codex app-server)로 일을 하나 시킨다. 표준 입력과 출력으로 JSON을 주고받는다(CodexSession).
// codex exec는 token을 끝날 때 한 번만 알려 주고 도중에 멈추면 알려 주지 않아, 금액 상한을 지킬 수 없다.
// 모델과 상관없는 설정과 허용 목록을 지키는 hook은 image에 있다(docker/agent/codex).
// 자원이 API key면 환경 변수로 넘긴다. ChatGPT 구독이면 서버에서 로그인한 것의 접근 token만 파일로 넣고, 모델을 부르기 전에 지운다(CodexLogins).
class CodexCliAgentRunner(
    private val launcher: AgentLauncher,
    private val credentials: ResourceCredentials,
    private val modelPrices: ModelPrices,
    private val jsonMapper: JsonMapper,
    private val logins: CodexLogins,
    // 멈추라고 하고 기다리는 시간.
    private val grace: Duration = Duration.ofSeconds(20),
) : AgentRunner {
    override fun run(job: AgentJob): AgentResult {
        val agent: AgentProfile = job.assignment.agent.profile
        val resource: AgentResource = job.assignment.reservation.resource
        val isSubscription: Boolean = resource.type == ResourceType.CODEX_SUBSCRIPTION
        // 등록한 뒤에 설정에서 가격을 뺐다. 상한을 지킬 수 없으므로 실행하지 않는다.
        val price: ModelPrice = modelPrices.find(agent.model)
            ?: return AgentResult(AgentOutcome.FAILED, failureReason = "모델 ${agent.model}의 가격이 설정(ade.model-prices)에 없습니다.", agentStarted = false)
        // 로그인이 없거나 갱신하지 못했으면 container를 띄우지 않는다.
        val login: StartupFiles? = if (!isSubscription) null else try {
            StartupFiles(DockerCodexLoginRefresher.CODEX_HOME, mapOf(CodexLogins.FILE to logins.prepare(resource, agent.timeLimit)))
        } catch (e: CodexLoginException) {
            return AgentResult(AgentOutcome.FAILED, failureReason = e.message, agentStarted = false)
        }

        val running: RunningAgent = launcher.start(job, COMMAND, environment(agent, if (isSubscription) null else credentials.get(resource)), login)
        // 사람이 취소했거나, 세션이 더 실행하면 안 된다고 보았을 때 온다.
        val stop = CancelSignal()
        job.cancel.received.thenRun(stop::send)
        val session = CodexSession(
            running.process.outputStream, jsonMapper, agent.model, price, agent.budgetUsd, promptWithRole(job), onViolation = stop::send, onAction = job.onAction,
            login = login?.let { CodexLoginSession(CHATGPT_PROVIDER, running::removeStartupFiles) },
        )
        val streams = AgentStreams(running.process, credentials, session::accept)
        // 시간 안에 스스로 끝났는지.
        val finished: Boolean = running.use {
            session.open()
            val exited: Boolean = running.waitFor(agent.timeLimit, stop)
            if (exited || stop(running, session)) {
                streams.join(grace)
            }
            exited
        }
        streams.join()

        return toResult(job, session, finished, running.image).also { streams.logProblems("attempt=${job.attempt.id.value}", it, running.process.exitValue()) }
    }

    // key는 API key로 실행할 때만 있다.
    private fun environment(agent: AgentProfile, key: String?): Map<String, String> = listOfNotNull(
        key?.let { "CODEX_API_KEY" to it },
        // hook이 읽는다. 한 줄에 하나다.
        "ADE_ALLOWED_TOOLS" to agent.allowedTools.joinToString("\n"),
    ).toMap()

    // 하던 일을 멈추면 세션이 입력을 닫고, 그러면 codex가 끝난다. 듣지 않으면 SIGTERM을 보낸다.
    // 둘 다 듣지 않으면 false다. 닫을 때 강제로 끝난다.
    private fun stop(running: RunningAgent, session: CodexSession): Boolean {
        fun exits(): Boolean = running.process.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS)
        if (session.interrupt() && exits()) return true
        running.signal("TERM")
        return exits()
    }

    private fun toResult(job: AgentJob, session: CodexSession, finished: Boolean, image: String): AgentResult {
        val agent: AgentProfile = job.assignment.agent.profile
        val end: CodexEnd? = session.end
        val (outcome: AgentOutcome, reason: String?) = when {
            session.violation == CodexViolation.UNCHECKED_TOOL -> AgentOutcome.FAILED to "허용 목록을 확인하지 못한 도구를 써서 멈췄습니다."
            // 멈추라고 하는 사이에 일을 마쳤으면 성공이다.
            end?.succeeded == true -> AgentOutcome.SUCCEEDED to null
            job.cancel.isReceived && !finished -> AgentOutcome.CANCELED to "사람이 취소해 멈췄습니다."
            session.violation == CodexViolation.OVER_BUDGET -> AgentOutcome.BUDGET_EXCEEDED to "비용 상한 ${agent.budgetUsd.toPlainString()}달러를 넘겨 멈췄습니다."
            session.violation == CodexViolation.REQUEST_REJECTED && session.isLoginRejected && isSubscription(job) ->
                AgentOutcome.FAILED to "ChatGPT 로그인이 거절됐습니다. ${CodexLogins.LOGIN_AGAIN} 거절한 이유: ${session.refusal}"
            session.violation == CodexViolation.REQUEST_REJECTED -> AgentOutcome.FAILED to "모델 API가 요청을 거절했습니다: ${session.refusal}"
            !finished -> AgentOutcome.TIMED_OUT to "제한 시간(${agent.timeLimit.toSeconds()}초)을 넘겨 멈췄습니다."
            end == null -> AgentOutcome.FAILED to "에이전트가 결과를 남기지 않고 끝났습니다."
            end.unauthorized && isSubscription(job) -> AgentOutcome.FAILED to "ChatGPT 로그인이 거절됐습니다. ${CodexLogins.LOGIN_AGAIN} 거절한 이유: ${end.error}"
            end.limitExceeded -> AgentOutcome.LIMIT_EXCEEDED to "사용 한도에 걸렸습니다: ${end.error}"
            else -> AgentOutcome.FAILED to "에이전트가 오류로 끝났습니다: ${end.error}"
        }
        return AgentResult(
            outcome = outcome,
            finalResponse = session.finalResponse.takeIf { outcome == AgentOutcome.SUCCEEDED },
            failureReason = reason,
            sessionId = session.threadId,
            cliVersion = session.cliVersion,
            image = image,
            deniedTools = session.deniedTools,
            usage = session.usage,
            quotas = session.quotas,
            agentStarted = session.turnStarted,
        )
    }

    private fun isSubscription(job: AgentJob): Boolean = job.assignment.reservation.resource.type == ResourceType.CODEX_SUBSCRIPTION

    companion object {
        private val COMMAND = listOf("codex", "app-server")

        // image의 설정(docker/agent/codex/config.toml)에 있는, ChatGPT 로그인의 접근 token으로 부르는 provider.
        const val CHATGPT_PROVIDER = "chatgpt"
    }
}
