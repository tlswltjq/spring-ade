package com.ade.api.ui

import com.ade.domain.AgentRuntime
import com.ade.domain.Check
import com.ade.domain.ProjectId
import com.ade.domain.ProjectRevision
import com.ade.domain.ProjectSettings
import com.ade.domain.RevisionId
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class SettingsChangeTest {
    private val test = check("./gradlew test", "auth")
    private val lint = check("npm run lint", "web")

    @Test
    @DisplayName("같은 것은 빼고 달라진 것만 돌려준다. 고르지 않은 에이전트는 서버의 기본값이라고 적는다")
    fun findsChangedSettings() {
        assertEquals(emptyList<String>(), changes(revision(), revision()))
        assertEquals(
            listOf("Base branch: main -> develop", "Task agent: Server default (basic) -> kotlin", "Analysis agent: reader -> Server default (none)", "Setup profile: None -> node"),
            changes(revision(analyst = "reader"), revision(branch = "develop", agent = "kotlin", profile = "node")),
        )
        // 고른 이름은 같아도 서버의 설정에서 내용이 바뀌었을 수 있다.
        assertEquals(
            listOf("Setup script: None -> mise install", "Allowed hosts: 서버의 기본 목록(docker/proxy/allowed-hosts.txt) -> a.dev, b.dev"),
            changes(revision(), revision(runtime = AgentRuntime("ade-agent", "mise install", setOf("b.dev", "a.dev")))),
        )
    }

    @Test
    @DisplayName("검증은 더한 것, 없앤 것, 고친 것을 나누고, 차례만 바꿔도 알린다")
    fun findsChangedChecks() {
        assertEquals(listOf("Check: null -> npm run lint|web, 5 min"), changes(revision(test), revision(lint, test)))
        assertEquals(listOf("Check: ./gradlew test|auth, 5 min -> null"), changes(revision(test, lint), revision(lint)))
        // 명령이나 폴더 가운데 하나가 같으면 고친 것이다.
        assertEquals(
            listOf("Check: ./gradlew test|auth, 5 min -> ./gradlew test|auth, order, 5 min|Depends on: libs", "Check: npm run lint|web, 5 min -> npm test|web, 5 min"),
            changes(revision(test, lint), revision(Check(listOf("auth", "order"), "./gradlew test", LIMIT, listOf("libs")), check("npm test", "web"))),
        )
        // 똑같은 것을 두 번 적었다가 하나를 지웠다.
        assertEquals(listOf("Check: ./gradlew test|auth, 5 min -> null"), changes(revision(test, check("./gradlew test", "auth")), revision(test)))
        assertEquals(listOf("Check order: 1. ./gradlew test (auth)|2. npm run lint (web) -> 1. npm run lint (web)|2. ./gradlew test (auth)"), changes(revision(test, lint), revision(lint, test)))
    }

    private fun changes(active: ProjectRevision, latest: ProjectRevision): List<String> =
        SettingsChange.between(active, latest, taskDefault = "basic", analysisDefault = null).map { "${it.label}: ${it.before} -> ${it.after}".replace('\n', '|') }

    private fun check(command: String, path: String) = Check(listOf(path), command, LIMIT)

    private fun revision(vararg checks: Check, branch: String = "main", agent: String? = null, analyst: String? = null, profile: String? = null, runtime: AgentRuntime = AgentRuntime("ade-agent")) =
        ProjectRevision(RevisionId("rev"), ProjectId("prj"), 1, ProjectSettings(branch, agent, analyst, profile, checks.toList()), runtime, createdBy = null, Instant.EPOCH)

    companion object {
        private val LIMIT: Duration = Duration.ofMinutes(5)
    }
}
