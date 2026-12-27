package com.ade.api

import com.ade.AppModeTest
import com.ade.application.HandleDeliveries
import com.ade.domain.GitHubCredentialProvider
import com.ade.domain.InstallationStatus
import com.ade.domain.Project
import com.ade.domain.ProjectState
import com.ade.domain.RepositoryAccessLostException
import com.ade.domain.Viewer
import com.ade.storage.FakeGitHubApp
import java.util.UUID
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper

class WebhookApiTest(
    @param:Autowired private val mockMvc: MockMvc,
    @param:Autowired private val handleDeliveries: HandleDeliveries,
    @param:Autowired private val credentials: GitHubCredentialProvider,
    @param:Autowired private val jdbcClient: JdbcClient,
    @param:Autowired private val json: JsonMapper,
) : AppModeTest() {
    private val viewer: Viewer by lazy { testProjects.viewer().also { install(it) } }
    private val installation: Long by lazy { viewer.gitHubUserId }

    private fun project(name: String): Project = register(viewer, GITHUB.addRepository(installation, "${viewer.login}/$name", hasGit = false))

    @Test
    @DisplayName("서명이 맞는 것만 받는다. 한 byte만 달라도, 다른 secret이나 옛 방식의 서명이어도 거절하고 적지 않는다")
    fun verifiesSignature() {
        val body: ByteArray = """{"zen":"한글도 그대로 견준다"}""".toByteArray()
        val signature: String = FakeGitHubApp.sign(SECRET, body)
        val id = "sig-${UUID.randomUUID()}"

        fun assertRejected(content: ByteArray, given: String?) {
            send(id, "ping", content, given).andExpect(status().isUnauthorized).andExpect(jsonPath("$.code", equalTo("ADE-047")))
        }
        assertRejected(body, null)
        assertRejected(body, "")
        assertRejected(body, signature.removePrefix("sha256="))
        assertRejected(body, signature.uppercase())
        assertRejected(body, signature.dropLast(1))
        assertRejected(body, FakeGitHubApp.sign("another", body))
        assertRejected(body + ' '.code.toByte(), signature)
        assertEquals(null, statusOf(id))

        send(id, "ping", body, signature).andExpect(status().isAccepted)
        assertEquals("IGNORED", statusOf(id))
        // GitHub의 문서에 있는 예시다. JSON이 아니라 서명을 지난 뒤에 거절된다.
        assertEquals("sha256=757107ea0eb2509fc211221cce984b8a37570b6d7586c22c46f4379c8b043e17", FakeGitHubApp.sign("It's a Secret to Everybody", "Hello, World!".toByteArray()))
        val text: ByteArray = "Hello, World!".toByteArray()
        send(id, "ping", text, FakeGitHubApp.sign(SECRET, text)).andExpect(status().isBadRequest).andExpect(jsonPath("$.code", equalTo("ADE-049")))
        send(null, "ping", body, signature).andExpect(status().isBadRequest)
        val large = ByteArray(1024 * 1024 + 1) { ' '.code.toByte() }
        send(id, "ping", large, FakeGitHubApp.sign(SECRET, large)).andExpect(status().isContentTooLarge).andExpect(jsonPath("$.code", equalTo("ADE-048")))
    }

    @Test
    @DisplayName("지웠다는 통지를 받으면 GitHub에 묻기 전에 막고, 같은 것을 다시 받으면 아무것도 하지 않는다")
    fun blocksOnce() {
        val project: Project = project("app")
        assertTrue(credentials.access(project.ref).token.isNotEmpty())
        val before: Set<String> = GITHUB.issuedTokens
        // GitHub에 닿지 않아도 막는다.
        GITHUB.intercept = { exchange -> false.also { exchange.sendResponseHeaders(503, -1) } }
        val id: String = deliver("installation", "deleted")

        assertEquals(ProjectState.BLOCKED, get(project.id).state)
        assertThrows(RepositoryAccessLostException::class.java) { credentials.access(project.ref) }
        handleDeliveries.execute()
        assertEquals("RECEIVED", statusOf(id))
        assertTrue(jdbcClient.sql("select attempts from github_delivery where id = ? and next_try_at > received_at").param(id).query(Int::class.java).single() >= 1)

        GITHUB.intercept = { true }
        GITHUB.uninstall(installation)
        makeDue(id)
        handleDeliveries.execute()
        assertEquals("HANDLED", statusOf(id))
        assertEquals(InstallationStatus.REMOVED, installationRepository.find(installation)?.status)

        val version: Int = get(project.id).version
        deliver("installation", "deleted", id = id)
        assertEquals("HANDLED", statusOf(id))
        assertEquals(version, get(project.id).version)
        // 막힌 뒤에는 새 token도 받지 않았다.
        assertEquals(before, GITHUB.issuedTokens)
    }

    @Test
    @DisplayName("순서가 바뀌어 와도 GitHub의 지금 상태에 맞고, 막힌 것은 저절로 풀리지 않는다")
    fun ignoresOrder() {
        val project: Project = project("app")
        GITHUB.uninstall(installation)
        // 지운 뒤에 그 전의 것이 온다.
        deliver("installation", "deleted")
        deliver("installation_repositories", "added")
        deliver("installation", "created")
        deliver("installation", "unsuspend")
        handleDeliveries.execute()
        assertEquals(InstallationStatus.REMOVED to ProjectState.BLOCKED, installationRepository.find(installation)?.status to get(project.id).state)

        // 멈췄다가 푼 것이 거꾸로 와도, 제때 온 것과 결과가 같다.
        val other: Viewer = testProjects.viewer().also { install(it) }
        val second: Project = register(other, GITHUB.addRepository(other.gitHubUserId, "${other.login}/app", hasGit = false))
        deliver("installation", "unsuspend", installationId = other.gitHubUserId)
        deliver("installation", "suspend", installationId = other.gitHubUserId)
        handleDeliveries.execute()
        assertEquals(InstallationStatus.ACTIVE to ProjectState.BLOCKED, installationRepository.find(other.gitHubUserId)?.status to get(second.id).state)
    }

    @Test
    @DisplayName("저장소를 빼거나 지웠다는 통지는 그 저장소만 막고, 이름이 바뀌었다는 통지는 이름을 맞춘다")
    fun handlesRepositories() {
        val removed: Project = project("removed")
        val deleted: Project = project("deleted")
        val renamed: Project = project("renamed")
        listOf(removed, deleted).forEach { GITHUB.removeFromInstallation(it.repository.id) }
        GITHUB.rename(renamed.repository.id, "${viewer.login}/new-name")

        deliver("installation_repositories", "removed", mapOf("repositories_removed" to listOf(mapOf("id" to removed.repository.id, "full_name" to removed.repository.name))))
        deliver("repository", "deleted", mapOf("repository" to mapOf("id" to deleted.repository.id)))
        assertEquals(listOf(ProjectState.BLOCKED, ProjectState.BLOCKED, ProjectState.READY), listOf(removed, deleted, renamed).map { get(it.id).state })
        deliver("repository", "renamed", mapOf("repository" to mapOf("id" to renamed.repository.id)))
        handleDeliveries.execute()

        assertEquals(ProjectState.READY to "${viewer.login}/new-name", get(renamed.id).let { it.state to it.repository.name })
        assertEquals("IGNORED", statusOf(deliver("issue_comment", "created")))
    }

    private fun deliver(event: String, action: String, more: Map<String, Any> = emptyMap(), installationId: Long = installation, id: String = "${UUID.randomUUID()}"): String {
        val body: ByteArray = json.writeValueAsBytes(mapOf("action" to action, "installation" to mapOf("id" to installationId)) + more)
        send(id, event, body, FakeGitHubApp.sign(SECRET, body)).andExpect(status().isAccepted)
        return id
    }

    private fun send(id: String?, event: String, body: ByteArray, signature: String?): ResultActions {
        val request: MockHttpServletRequestBuilder = post("/webhooks/github").header(HttpHeaders.HOST, "localhost:8080").contentType(MediaType.APPLICATION_JSON).content(body).header("X-GitHub-Event", event)
        id?.let { request.header("X-GitHub-Delivery", it) }
        signature?.let { request.header("X-Hub-Signature-256", it) }
        return mockMvc.perform(request)
    }

    private fun statusOf(id: String): String? = jdbcClient.sql("select status from github_delivery where id = ?").param(id).query(String::class.java).optional().orElse(null)

    private fun makeDue(id: String) = jdbcClient.sql("update github_delivery set next_try_at = received_at where id = ?").param(id).update()
}
