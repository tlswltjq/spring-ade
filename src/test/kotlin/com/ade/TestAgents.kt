package com.ade

import com.ade.domain.AgentAssignment
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AgentResources
import com.ade.domain.BillingType
import com.ade.domain.AnalysisToolNames
import com.ade.domain.AttemptId
import com.ade.domain.RegisteredAgent
import com.ade.domain.Reservation
import com.ade.domain.ResourceType
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import org.springframework.test.util.ReflectionTestUtils

// 테스트에서 쓰는 에이전트와 시도. 상관있는 값만 적는다.
// 이름의 기본값은 테스트 설정의 기본 에이전트(ade.default-agent)다.
fun testAgent(
    model: String = "some-model",
    role: String? = null,
    allowedTools: List<String> = listOf("Edit"),
    timeLimit: Duration = Duration.ofMinutes(1),
    budgetUsd: BigDecimal = BigDecimal(5),
    name: String = "kotlin-backend",
    executor: AgentExecutor = AgentExecutor.CLAUDE_CLI,
    fallback: String? = null,
) = AgentProfile(name, executor, model, role, allowedTools, timeLimit, budgetUsd, fallback)

// OpenAI의 API key를 쓰는 에이전트. 구독을 쓰는 에이전트와 자원이 다르다.
fun testCodex(name: String = "codex", budgetUsd: BigDecimal = BigDecimal(5)) = testAgent(name = name, model = "gpt-6.2-sol", executor = AgentExecutor.CODEX_CLI, budgetUsd = budgetUsd)

// 분석을 맡는 에이전트. 가격이 정해진 모델이어야 등록된다(ade.model-prices).
fun testAnalyst(name: String = "analyst", budgetUsd: BigDecimal = BigDecimal(1)) = AgentProfile(
    name, AgentExecutor.SPRING_AI, "claude-opus-5-6", role = null, AnalysisToolNames.ALL, Duration.ofMinutes(1), budgetUsd,
)

fun testResource(type: ResourceType = ResourceType.CLAUDE_SUBSCRIPTION, name: String = "resource") =
    AgentResource(name, type, concurrency = 1, budgetUsd = if (type.billing == BillingType.SUBSCRIPTION) null else BigDecimal(100))

fun testAttempt(id: String = "att_1", taskId: String = "tsk_1") = TaskAttempt(AttemptId(id), TaskId(taskId), 1, Instant.EPOCH)

fun testAssignment(agent: AgentProfile = testAgent(), resource: AgentResource = testResource()) =
    AgentAssignment(RegisteredAgent(1, agent, Instant.EPOCH), Reservation(resource, resource.reservationFor(agent), "이유"))

// 서버를 다시 켜지 않고, 설정(ade.resources)에서 그 자원들을 지운 것처럼 바꾼다. 앞의 것을 돌려주므로 끝나면 set으로 되돌린다.
fun AgentResources.remove(vararg names: String): List<AgentResource> = all.also { before -> set(before.filterNot { it.name in names }) }

fun AgentResources.set(resources: List<AgentResource>) = ReflectionTestUtils.setField(this, "all", resources)

fun <T> AgentResources.without(vararg names: String, run: () -> T): T {
    val before: List<AgentResource> = remove(*names)
    return try {
        run()
    } finally {
        set(before)
    }
}
