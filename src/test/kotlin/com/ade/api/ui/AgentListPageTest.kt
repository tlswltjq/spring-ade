package com.ade.api.ui

import com.ade.domain.AgentExecutor
import com.ade.domain.AgentResource
import com.ade.domain.DefaultAgents
import com.ade.domain.RegisteredAgent
import com.ade.domain.ResourceState
import com.ade.domain.ResourceType
import com.ade.domain.ResourceUsage
import com.ade.testAgent
import com.ade.testResource
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class AgentListPageTest {
    @Test
    @DisplayName("저장소가 모두 같은 에이전트에 맡기면 저장소를 적지 않는다")
    fun hidesRepositoriesOfSharedDefault() {
        val page: AgentListPage = page(DefaultAgents("api", null, repositories = listOf("octo/api", "octo/web")), "api", "web")

        assertEquals(listOf("api Task default", "web null"), page.agents.map { "${it.name} ${it.duty}" })
        assertEquals(emptyList<String>(), page.warnings)
    }

    @Test
    @DisplayName("저장소마다 다르면 어느 저장소의 기본 에이전트인지, 무엇이 없는지 보여 준다")
    fun showsRepositoriesOfEachDefault() {
        val repositories: List<String> = listOf("octo/api", "octo/web", "octo/tool", "octo/admin")
        val page: AgentListPage = page(DefaultAgents(null, null, mapOf("octo/web" to "web", "octo/admin" to "web", "octo/tool" to "tool"), repositories), "web")

        assertEquals(listOf("web Task default: octo/web, octo/admin"), page.agents.map { "${it.name} ${it.duty}" })
        assertEquals(
            listOf(
                "octo/api의 기본 에이전트가 없어 이슈의 /ade 댓글을 맡을 수 없습니다. ade-local.yml의 ade.default-agent에 이름을 적고 서버를 다시 켭니다.",
                "octo/tool의 기본 에이전트(tool)를 아직 등록하지 않아 이슈의 /ade 댓글을 맡을 수 없습니다.",
            ),
            page.warnings,
        )
    }

    @Test
    @DisplayName("새로 등록하는 화면은 지금 쓸 자원이 있는 실행기를 먼저 보이고 골라 둔다. 자원이 없거나 기간이 끝난 것도 남겨 표시한다")
    fun putsUsableExecutorsFirst() {
        fun form(vararg resources: AgentResource): AgentFormPage {
            val states: List<ResourceState> = resources.map { ResourceState(it, ResourceUsage(0, BigDecimal.ZERO, BigDecimal.ZERO), emptyList()) }
            val usable: Set<AgentExecutor> = AgentFormPage.usable(states, Times(Clock.systemUTC()))
            return AgentFormPage.of(AgentForm.empty(usable), current = null, emptyList(), states, usable, unsent = false)
        }
        val ended = AgentResource("old", ResourceType.ANTHROPIC_API_KEY, 1, expiresAt = Instant.EPOCH, budgetUsd = BigDecimal(10))

        fun describe(page: AgentFormPage): List<String> = page.executors.map { "${it.value}${if ("쓸 수 있는 자원 없음" in it.label) " 없음" else ""}${if (it.selected) " 선택" else ""}" }
        assertEquals(listOf("CODEX_CLI 선택", "CLAUDE_CLI 없음", "SPRING_AI 없음"), describe(form(testResource(ResourceType.OPENAI_API_KEY), ended)))
        assertEquals(listOf("CLAUDE_CLI 선택", "CODEX_CLI 없음", "SPRING_AI 없음"), describe(form(testResource())))
        assertEquals(listOf("CLAUDE_CLI 없음 선택", "CODEX_CLI 없음", "SPRING_AI 없음"), describe(form()))
    }

    @Test
    @DisplayName("기본 에이전트에 코드를 고칠 도구가 없으면 알린다")
    fun warnsReadOnlyDefault() {
        val reader = RegisteredAgent(1, testAgent(name = "reader", allowedTools = listOf("Read")), Instant.now())

        val page: AgentListPage = AgentListPage.of(listOf(reader), emptyMap(), DefaultAgents("reader", null), emptyList(), Times(Clock.systemUTC()))

        assertEquals(listOf("기본 에이전트(reader)에 코드를 고칠 도구가 없어 이슈의 /ade 댓글을 맡을 수 없습니다."), page.warnings)
    }

    private fun page(defaults: DefaultAgents, vararg names: String): AgentListPage =
        AgentListPage.of(names.map { RegisteredAgent(1, testAgent(name = it), Instant.now()) }, emptyMap(), defaults, emptyList(), Times(Clock.systemUTC()))
}
