package com.ade

import com.ade.domain.AgentAssignment
import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AnalysisToolNames
import com.ade.domain.AttemptId
import com.ade.domain.RegisteredAgent
import com.ade.domain.Reservation
import com.ade.domain.ResourceSelection
import com.ade.domain.ResourceType
import com.ade.domain.SelectionMode
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

// 테스트에서 쓰는 에이전트와 시도. 상관있는 값만 적는다.
// 이름의 기본값은 테스트 설정의 기본 에이전트(ade.default-agent)다.
fun testAgent(
    model: String = "some-model",
    resource: String = "resource",
    role: String? = null,
    allowedTools: List<String> = listOf("Edit"),
    timeLimit: Duration = Duration.ofMinutes(1),
    budgetUsd: BigDecimal = BigDecimal(5),
    name: String = "kotlin-backend",
    selection: ResourceSelection = ResourceSelection(SelectionMode.FIXED, listOf(resource)),
    executor: AgentExecutor = AgentExecutor.CLAUDE_CLI,
    fallback: String? = null,
) = AgentProfile(name, executor, model, role, allowedTools, selection, timeLimit, budgetUsd, fallback)

// 분석을 맡는 에이전트. 가격이 정해진 모델이어야 등록된다(ade.model-prices).
fun testAnalyst(name: String = "analyst", budgetUsd: BigDecimal = BigDecimal(1)) = AgentProfile(
    name, AgentExecutor.SPRING_AI, "claude-opus-5-6", role = null, AnalysisToolNames.ALL,
    ResourceSelection(SelectionMode.FIXED, listOf("anthropic-key")), Duration.ofMinutes(1), budgetUsd,
)

fun testResource(type: ResourceType = ResourceType.CLAUDE_SUBSCRIPTION, name: String = "resource") =
    AgentResource(name, type, concurrency = 1, expiresAt = null, budgetUsd = if (type == ResourceType.CLAUDE_SUBSCRIPTION) null else BigDecimal(100))

fun testAttempt(id: String = "att_1", taskId: String = "tsk_1") = TaskAttempt(AttemptId(id), TaskId(taskId), 1, Instant.EPOCH)

fun testAssignment(agent: AgentProfile = testAgent(), resource: AgentResource = testResource()) =
    AgentAssignment(RegisteredAgent(1, agent, Instant.EPOCH), Reservation(resource, resource.reservationFor(agent), "이유"))
