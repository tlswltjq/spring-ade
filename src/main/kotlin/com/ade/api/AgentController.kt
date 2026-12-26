package com.ade.api

import com.ade.application.GetAgentVersions
import com.ade.application.GetAgents
import com.ade.application.RegisterAgent
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceSelection
import com.ade.domain.SelectionMode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController

@RestController
class AgentController(
    private val registerAgent: RegisterAgent,
    private val getAgents: GetAgents,
    private val getAgentVersions: GetAgentVersions,
) {
    // 등록하거나 고치고, 마지막 버전을 돌려준다. 본문에 적지 않은 값은 앞의 버전에서 가져오지 않고 기본값이 된다.
    @PutMapping("/agents/{name}")
    fun register(@PathVariable name: String, @RequestBody request: AgentRequest): AgentResponse =
        AgentResponse.from(registerAgent.execute(request.toProfile(name)))

    @GetMapping("/agents")
    fun getAll(): List<AgentResponse> = getAgents.execute().map { AgentResponse.from(it) }

    // 모든 버전. 새 것부터다.
    @GetMapping("/agents/{name}")
    fun getVersions(@PathVariable name: String): List<AgentResponse> = getAgentVersions.execute(name).map { AgentResponse.from(it) }
}

class AgentRequest(
    val executor: AgentExecutor?,
    val model: String?,
    val role: String?,
    val allowedTools: List<String>?,
    val selection: SelectionMode?,
    // 자원의 이름.
    val resources: List<String>?,
    val timeLimitMinutes: Long?,
    val budgetUsd: BigDecimal?,
    // 자원을 지금 쓸 수 없을 때 작업을 이어 맡을 에이전트의 이름.
    val fallback: String?,
) {
    fun toProfile(name: String): AgentProfile = try {
        val executor: AgentExecutor = executor ?: AgentExecutor.CLAUDE_CLI
        AgentProfile(
            name = name,
            executor = executor,
            model = requireNotNull(model) { "모델을 적지 않았습니다." },
            role = role,
            allowedTools = allowedTools ?: executor.tools ?: DEFAULT_TOOLS,
            selection = ResourceSelection(selection ?: SelectionMode.FIXED, resources.orEmpty()),
            timeLimit = timeLimitMinutes?.let { Duration.ofMinutes(it) } ?: DEFAULT_TIME_LIMIT,
            budgetUsd = budgetUsd ?: DEFAULT_BUDGET,
            fallback = fallback,
        )
    } catch (e: IllegalArgumentException) {
        throw InvalidAgentRequestException(e.message)
    } catch (e: ArithmeticException) {
        // Duration이 담을 수 없는 시간이다.
        throw InvalidAgentRequestException("시간 상한이 올바르지 않습니다.")
    }

    companion object {
        // 도구를 정해 두지 않은 실행기(CLAUDE_CLI, CODEX_CLI)의 기본값.
        // rm과 mv가 없으면 파일을 지우거나 옮기는 이슈를 끝내지 못한다. ./gradlew로 무엇이든 실행할 수 있어, 빼도 더 안전해지지 않는다. 경계는 container다.
        // 에이전트는 저장소에 묶이지 않아 README의 "실행 환경"에서 확인한 언어의 것을 모두 둔다. 설치하지 않은 명령은 실행되지 않는다.
        private val DEFAULT_TOOLS: List<String> = listOf("Read", "Edit", "Write") +
            listOf("./gradlew", "git status", "git diff", "rm", "mv", "npm", "npx", "node", "pnpm", "yarn", "python", "python3", "pip", "pytest", "uv", "go", "mvn", "./mvnw").map { "Bash($it *)" }
        private val DEFAULT_TIME_LIMIT: Duration = Duration.ofMinutes(30)
        private val DEFAULT_BUDGET = BigDecimal(5)
    }
}

class AgentResponse(
    val name: String,
    val version: Int,
    val executor: String,
    val model: String,
    val role: String?,
    val allowedTools: List<String>,
    val selection: String,
    val resources: List<String>,
    val timeLimitMinutes: Long,
    val budgetUsd: BigDecimal,
    val fallback: String?,
    val registeredAt: Instant,
) {
    companion object {
        fun from(agent: RegisteredAgent) = with(agent.profile) {
            AgentResponse(
                name = name,
                version = agent.version,
                executor = executor.name,
                model = model,
                role = role,
                allowedTools = allowedTools,
                selection = selection.mode.name,
                resources = selection.resources,
                timeLimitMinutes = timeLimit.toMinutes(),
                budgetUsd = budgetUsd,
                fallback = fallback,
                registeredAt = agent.registeredAt,
            )
        }
    }
}

// 요청 본문이나 이름의 값이 올바르지 않다.
// message는 무엇이 틀렸는지다. 화면에 그대로 보여 준다.
class InvalidAgentRequestException(message: String?) : RuntimeException(message)
