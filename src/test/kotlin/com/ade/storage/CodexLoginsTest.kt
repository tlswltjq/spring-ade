package com.ade.storage

import com.ade.domain.ResourceCredentials
import com.ade.domain.ResourceType
import com.ade.testResource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@ExtendWith(OutputCaptureExtension::class)
class CodexLoginsTest(
    @param:TempDir private val directory: Path,
) {
    private val now: Instant = Instant.parse("2026-12-30T00:00:00Z")
    private val resource = testResource(ResourceType.CODEX_SUBSCRIPTION)
    private val timeLimit: Duration = Duration.ofMinutes(30)

    // 갱신을 부른 횟수와, 갱신이 할 일.
    private var refreshes = 0
    private var onRefresh: () -> Unit = { throw IllegalStateException("로그인 서버에 닿지 못했다") }

    private fun logins(): CodexLogins = CodexLogins(
        mapOf(resource.name to directory),
        refresher = {
            refreshes++
            onRefresh()
        },
        Clock.fixed(now, ZoneOffset.UTC),
    )

    @Test
    @DisplayName("agent에 넘기는 사본에는 접근 token만 있다. 갱신 token, 함께 든 API key, 모르는 값은 넘기지 않는다")
    fun copiesOnlyAccessToken() {
        val access: String = testCodexToken(now.plus(Duration.ofDays(5)))
        Files.writeString(
            directory.resolve("auth.json"),
            """{"auth_mode":"chatgpt","OPENAI_API_KEY":"sk-proj-left-over","tokens":{"id_token":"$access","access_token":"$access","refresh_token":"refresh-secret","account_id":"acct_test","new_secret":"future"},"last_refresh":"2026-12-29T00:00:00Z","agent_identity":"future"}""",
        )

        val copy: String = logins().prepare(resource, timeLimit)

        val root: JsonNode = JsonMapper().readTree(copy)
        assertEquals(setOf("auth_mode", "OPENAI_API_KEY", "tokens", "last_refresh"), root.properties().map { it.key }.toSet())
        assertEquals("""{"id_token":"$access","access_token":"$access","refresh_token":"","account_id":"acct_test"}""", root.path("tokens").toString())
        assertTrue(root.path("OPENAI_API_KEY").isNull)
        listOf("refresh-secret", "sk-proj-left-over", "future").forEach { assertFalse(it in copy, it) }
        assertEquals(0, refreshes)
    }

    @Test
    @DisplayName("접근 token이 실행하는 동안 만료될 것 같으면 먼저 갱신하고, 갱신한 것을 넘긴다")
    fun refreshesBeforeExpiry() {
        // 제한 시간 30분에 여유 5분을 더한 것보다 조금 길면 그대로 쓴다.
        writeTestCodexLogin(directory, testCodexToken(now.plus(Duration.ofMinutes(36)), "long"))
        assertTrue("long-" in claims(logins().prepare(resource, timeLimit)))
        assertEquals(0, refreshes)

        val fresh: String = testCodexToken(now.plus(Duration.ofDays(10)), "fresh")
        onRefresh = { writeTestCodexLogin(directory, fresh, refreshToken = "rotated-refresh-token") }
        writeTestCodexLogin(directory, testCodexToken(now.plus(Duration.ofMinutes(34)), "short"))

        val copy: String = logins().prepare(resource, timeLimit)

        assertEquals(1, refreshes)
        assertTrue(fresh in copy && "rotated-refresh-token" !in copy, copy)
    }

    @Test
    @DisplayName("갱신하지 못했어도 접근 token이 남아 있으면 그것으로 실행한다. 만료됐으면 다시 로그인하라고 알린다")
    fun failsWhenExpiredAndNotRefreshed() {
        writeTestCodexLogin(directory, testCodexToken(now.plus(Duration.ofMinutes(10)), "left"))
        assertTrue("left-" in claims(logins().prepare(resource, timeLimit)))
        assertEquals(1, refreshes)

        listOf(now.plus(Duration.ofSeconds(90)), now.minus(Duration.ofDays(1))).forEach { expiresAt ->
            writeTestCodexLogin(directory, testCodexToken(expiresAt))
            val failure = assertThrows(CodexLoginException::class.java) { logins().prepare(resource, timeLimit) }
            assertEquals("ChatGPT 로그인이 만료됐고 갱신하지 못했습니다. ${CodexLogins.LOGIN_AGAIN}", failure.message)
        }
    }

    @Test
    @DisplayName("갱신하지 못한 이유를 로그에 남길 때 token은 가린다")
    fun masksTokensInLog(output: CapturedOutput) {
        val access: String = testCodexToken(now.plus(Duration.ofMinutes(10)), "left")
        val other: String = testCodexToken(now.plus(Duration.ofDays(1)), "other")
        writeTestCodexLogin(directory, access)
        onRefresh = { throw IllegalStateException("Codex가 갱신하지 못했다: rejected $access and $other") }

        logins().prepare(resource, timeLimit)

        val line: String = output.out.lines().single { "Codex의 로그인을 갱신하지 못했다" in it }
        assertTrue(line.endsWith("rejected ${access.substringBefore('.')}.*** and ***"), line)
    }

    @Test
    @DisplayName("만료를 읽을 수 없는 token은 실행할 때마다 갱신해 보고 그대로 쓴다")
    fun refreshesUnreadableToken() {
        writeTestCodexLogin(directory, "opaque-access-token")

        assertTrue("opaque-access-token" in logins().prepare(resource, timeLimit))
        assertEquals(1, refreshes)
    }

    @Test
    @DisplayName("로그인하지 않았거나 ChatGPT 로그인이 아니거나 파일이 깨졌으면 다시 로그인하라고 알린다. 이유에 token을 적지 않는다")
    fun tellsToLogIn() {
        fun failure(): String = assertThrows(CodexLoginException::class.java) { logins().prepare(resource, timeLimit) }.message!!

        assertEquals("ChatGPT 로그인이 없습니다. ${CodexLogins.LOGIN_AGAIN}", failure())
        Files.writeString(directory.resolve("auth.json"), """{"auth_mode":"apikey","OPENAI_API_KEY":"sk-proj-secret-key","tokens":null}""")
        assertTrue(failure().endsWith("ChatGPT로 로그인한 것이 아닙니다. ${CodexLogins.LOGIN_AGAIN}"))
        Files.writeString(directory.resolve("auth.json"), """{"tokens":{"access_token":"secret-and-broken""")
        assertTrue(failure().endsWith("Codex가 쓴 모양이 아닙니다. ${CodexLogins.LOGIN_AGAIN}"))
        assertFalse("secret" in failure())
        assertEquals(0, refreshes)

        val other = testResource(ResourceType.CODEX_SUBSCRIPTION, name = "other")
        assertEquals("자원 other의 로그인 폴더(login-directory)가 설정에 없습니다.", assertThrows(CodexLoginException::class.java) { logins().prepare(other, timeLimit) }.message)
    }

    @Test
    @DisplayName("읽은 token은 글에서 가린다. 갱신하기 전의 것도 계속 가린다. 모든 JWT가 같은 첫 부분은 가리지 않는다")
    fun masksTokens() {
        val old: String = testCodexToken(now.plus(Duration.ofMinutes(1)), "old")
        val fresh: String = testCodexToken(now.plus(Duration.ofDays(10)), "fresh")
        writeTestCodexLogin(directory, old, refreshToken = "first-refresh-token-${"1".repeat(30)}")
        val logins: CodexLogins = logins()
        val credentials = ResourceCredentials(mapOf("key" to "configured-api-key"), logins)
        val header: String = old.substringBefore('.')

        // 서버가 켜질 때 읽은 것.
        assertEquals("Bearer $header.*** / *** / ***", credentials.mask("Bearer $old / first-refresh-token-${"1".repeat(30)} / configured-api-key"))

        onRefresh = { writeTestCodexLogin(directory, fresh, refreshToken = "second-refresh-token-${"2".repeat(30)}") }
        logins.prepare(resource, timeLimit)

        assertEquals("$header.*** $header.*** ***", credentials.mask("$old $fresh second-refresh-token-${"2".repeat(30)}"))
        // 다른 곳에서 만든 JWT의 첫 부분까지 가리지 않는다.
        assertEquals("$header.other", credentials.mask("$header.other"))
        // 잘린 것도 가린다.
        assertFalse(fresh.substringAfter('.').substring(30, 80) in credentials.mask(fresh.drop(60)))
    }

    private fun claims(copy: String): String =
        String(java.util.Base64.getUrlDecoder().decode(JsonMapper().readTree(copy).path("tokens").path("access_token").asString().split('.')[1]))
}
