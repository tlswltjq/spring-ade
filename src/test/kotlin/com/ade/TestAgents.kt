package com.ade

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentProfile
import com.ade.domain.AgentResource
import com.ade.domain.AttemptId
import com.ade.domain.Reservation
import com.ade.domain.ResourceType
import com.ade.domain.TaskAttempt
import com.ade.domain.TaskId
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

// 테스트에서 쓰는 에이전트와 시도. 상관있는 값만 적는다.
fun testAgent(
    model: String = "some-model",
    resource: String = "resource",
    role: String? = null,
    allowedTools: List<String> = listOf("Edit"),
    timeLimit: Duration = Duration.ofMinutes(1),
    budgetUsd: BigDecimal = BigDecimal(5),
) = AgentProfile("agent", AgentExecutor.CLAUDE_CLI, model, resource, role, allowedTools, timeLimit, budgetUsd)

fun testResource(type: ResourceType = ResourceType.CLAUDE_SUBSCRIPTION, name: String = "resource") =
    AgentResource(name, type, concurrency = 1, expiresAt = null, budgetUsd = if (type == ResourceType.CLAUDE_SUBSCRIPTION) null else BigDecimal(100))

fun testAttempt(id: String = "att_1", taskId: String = "tsk_1", agent: AgentProfile = testAgent(), resource: AgentResource = testResource()) =
    TaskAttempt(AttemptId(id), TaskId(taskId), 1, agent, Reservation(resource, resource.reservationFor(agent)), Instant.EPOCH)
