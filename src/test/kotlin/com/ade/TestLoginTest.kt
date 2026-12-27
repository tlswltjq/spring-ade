package com.ade

import com.ade.api.RawBrowser
import com.ade.api.RawResponse
import com.ade.domain.Viewer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import

// 다른 테스트가 쓰는 가짜 로그인(TestLogin)이 로그인과 CSRF 없이 app 모드의 화면을 열어 주는지 본다. 주소는 http://localhost다.
@Tag("db")
@Import(MySqlTestConfiguration::class, TestProjects::class, TestLogin::class, FakeUserGitHub::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["ade.mode=app"])
class TestLoginTest(
    @LocalServerPort port: Int,
    @param:Autowired private val testLogin: TestLogin,
    @param:Autowired private val testProjects: TestProjects,
) {
    private val browser = RawBrowser(port, "127.0.0.1:$port")

    @Test
    @DisplayName("정한 사람으로 로그인한 것이 되고, 이 컴퓨터의 주소면 cookie에 Secure가 없다")
    fun opensServer() {
        val viewer: Viewer = testProjects.viewer()
        testLogin.viewer = viewer
        assertTrue(viewer.login in browser.get("/ui/tasks").body)
        // 없는 작업이라 받으면 404다.
        assertEquals(404, browser.post("/ui/tasks/none/cancel").status)
        val started: RawResponse = browser.get("/ui/installations/new")
        assertTrue(started.location.startsWith("https://github.com/apps/ade/installations/new?state="), "$started")
        val cookie: String = started.headers("Set-Cookie").single()
        assertTrue("HttpOnly" in cookie && "SameSite=Lax" in cookie, cookie)
        assertFalse("Secure" in cookie, cookie)
    }
}
