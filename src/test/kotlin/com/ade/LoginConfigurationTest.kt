package com.ade

import com.ade.domain.AdeMode
import com.ade.domain.SiteAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class LoginConfigurationTest {
    @Test
    @DisplayName("로그인의 설정이 빠졌거나 틀리면 모두 알려 준다. 적은 값은 보여 주지 않는다")
    fun findsEveryProblem() {
        assertEquals(emptyList<String>(), problems(AdeProperties.App("https://ade.example.com", slug = "my-ade", clientId = "client", clientSecret = "secret", operatorId = 1)))
        assertEquals(
            listOf("ade.app.base-url", "ade.app.client-id", "ade.app.operator-id", "ade.app.slug"),
            problems(AdeProperties.App()).map { it.substringBefore("에는").substringBefore("를") },
        )
        val wrong: List<String> = problems(AdeProperties.App("http://wrong.example", slug = "wrong/slug", clientId = "client", clientSecret = "wrong secret", operatorId = -7, webUrl = "http://wrong.example"))
        assertTrue(wrong.any { it.startsWith("ade.app.web-url") } && wrong.none { "wrong" in it || "-7" in it }, "$wrong")
        assertTrue(problems(AdeProperties.App("https://ade.example.com", slug = "my-ade", clientId = "client", clientSecret = "wrong\nsecret", operatorId = 1)).single().startsWith("ade.app.client-secret"))
    }

    @Test
    @DisplayName("app의 설정이 틀리면 서버가 뜨지 않는다. local이면 보지 않는다")
    fun stopsServer() {
        val runner: ApplicationContextRunner = ApplicationContextRunner().withUserConfiguration(PropertiesOnly::class.java, LoginConfiguration::class.java)
            .withPropertyValues("ade.app.base-url=http://secret.example")
        runner.withPropertyValues("ade.mode=app").run { context ->
            val message: String = generateSequence(context.startupFailure) { it.cause }.last().message.orEmpty()
            assertTrue(message.startsWith("ade.app.base-url에는 https://") && "secret" !in message, message)
        }
        runner.run { assertFalse(it.containsBean("siteAddress")) }
    }

    @Test
    @DisplayName("https의 주소거나 이 컴퓨터의 주소만 받는다. 경로와 비밀번호는 받지 않는다")
    fun checksBaseUrl() {
        fun accepts(url: String): Boolean = problems(AdeProperties.App(url, slug = "my-ade", clientId = "client", clientSecret = "secret", operatorId = 1)).isEmpty()
        listOf("https://ade.example.com", "https://ade.example.com/", "https://ade.example.com:8443", "http://localhost:8080", "http://127.0.0.1:8080", "http://[::1]:8080").forEach { assertTrue(accepts(it), it) }
        listOf("", "ade.example.com", "http://ade.example.com", "http://localhost.example", "ftp://localhost", "https://", "https://a b", "https://ade.example.com/ade", "https://ade.example.com?x=1", "https://user:pw@ade.example.com").forEach { assertFalse(accepts(it), it) }

        val secure = SiteAddress("https://ADE.example.com/")
        assertEquals("https://ade.example.com" to true, secure.url to secure.isSecure)
        assertEquals(listOf(true, true, true, false, false, false), listOf("ade.example.com", "Ade.Example.com", "ade.example.com:443", "ade.example.com:80", "example.com", null).map(secure::isHost))
        val local = SiteAddress("http://localhost:8080")
        assertEquals(listOf(true, false, false), listOf("localhost:8080", "localhost", "127.0.0.1:8080").map(local::isHost))
        assertFalse(local.isSecure)
    }

    @EnableConfigurationProperties(AdeProperties::class)
    private class PropertiesOnly

    private fun problems(app: AdeProperties.App): List<String> = LoginConfiguration().problems(AdeProperties(mode = AdeMode.APP, app = app))
}
