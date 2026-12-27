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
            listOf("기준 브랜치: main -> develop", "작업 에이전트: 서버 기본값 (basic) -> kotlin", "분석 에이전트: reader -> 서버 기본값 (없음)", "준비 방법: 없음 -> node"),
            changes(revision(analyst = "reader"), revision(branch = "develop", agent = "kotlin", profile = "node")),
        )
        // 고른 이름은 같아도 서버의 설정에서 내용이 바뀌었을 수 있다.
        assertEquals(
            listOf("준비 스크립트: 없음 -> mise install", "허용한 주소: 서버의 기본 목록(docker/proxy/allowed-hosts.txt) -> a.dev, b.dev"),
            changes(revision(), revision(runtime = AgentRuntime("ade-agent", "mise install", setOf("b.dev", "a.dev")))),
        )
    }

    @Test
    @DisplayName("검증은 더한 것, 없앤 것, 고친 것을 나누고, 차례만 바꿔도 알린다")
    fun findsChangedChecks() {
        assertEquals(listOf("검증: null -> npm run lint|web, 5 min"), changes(revision(test), revision(lint, test)))
        assertEquals(listOf("검증: ./gradlew test|auth, 5 min -> null"), changes(revision(test, lint), revision(lint)))
        // 명령이나 폴더 가운데 하나가 같으면 고친 것이다.
        assertEquals(
            listOf("검증: ./gradlew test|auth, 5 min -> ./gradlew test|auth, order, 5 min|함께 보는 폴더: libs", "검증: npm run lint|web, 5 min -> npm test|web, 5 min"),
            changes(revision(test, lint), revision(Check(listOf("auth", "order"), "./gradlew test", LIMIT, listOf("libs")), check("npm test", "web"))),
        )
        // 똑같은 것을 두 번 적었다가 하나를 지웠다.
        assertEquals(listOf("검증: ./gradlew test|auth, 5 min -> null"), changes(revision(test, check("./gradlew test", "auth")), revision(test)))
        assertEquals(listOf("검증 차례: 1. ./gradlew test (auth)|2. npm run lint (web) -> 1. npm run lint (web)|2. ./gradlew test (auth)"), changes(revision(test, lint), revision(lint, test)))
    }

    @Test
    @DisplayName("검증을 고치면서 차례도 바꾸면 둘 다 알린다. 화면에 같은 글로 보여도 다른 설정이면 알린다")
    fun findsHiddenChanges() {
        val changed: List<String> = changes(revision(test, lint), revision(check("npm run lint", "web"), check("./gradlew check", "auth")))
        assertEquals(listOf("검증: ./gradlew test|auth, 5 min -> ./gradlew check|auth, 5 min"), changed.filter { it.startsWith("검증: ") })
        assertEquals(1, changed.count { it.startsWith("검증 차례: ") }, changed.toString())
        assertEquals(1, changes(revision(Check(listOf("a, b"), "make", LIMIT)), revision(Check(listOf("a", "b"), "make", LIMIT))).size)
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
